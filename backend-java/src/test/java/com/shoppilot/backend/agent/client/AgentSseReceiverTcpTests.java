package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.config.AgentClientConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.agent.client.AgentStreamClientTests.*;
import static com.shoppilot.backend.agent.client.AgentSseReceiverTests.*;
import static org.assertj.core.api.Assertions.*;

class AgentSseReceiverTcpTests {
    @Test void oneEntityWriteLargerThanEightKibRequiresMultipleReceiverReads()throws Exception {
        // 仅此小夹具使用 24 KiB 数组；16 MiB 边界夹具仍按需生成。
        byte[] body=bodyAtSize(24_576,"\n").readNBytes(24_576);
        try(var peer=new Peer((socket,release)->{headers(socket,"Content-Length: "+body.length);socket.getOutputStream().write(body);socket.getOutputStream().flush();})){
            var result=(AgentSseReceiver.Complete)new AgentSseReceiver(peer.open(),context()).receive();
            assertThat(result.readBytes()).isEqualTo(24_576L);assertThat(result.acceptedBytes()).isEqualTo(24_576L);
            assertThat(result.result().answer().orElseThrow().text()).isEqualTo("已验证😀");
        }
    }

    @ParameterizedTest @ValueSource(strings={"content-length-bulk","content-length-fragments","chunked-single-byte","chunked-bulk"})
    void realHttpEntityDecodingPreservesUnicodeAcrossArbitraryTcpCoalescing(String mode)throws Exception {
        byte[] body=bytes(success(true,"\r\n")+heartbeat("\n"));
        try(var peer=new Peer((socket,release)->{
            boolean chunked=mode.startsWith("chunked");headers(socket,chunked?"Transfer-Encoding: chunked":"Content-Length: "+body.length);
            int chunk=mode.endsWith("bulk")?body.length:1;
            for(int off=0;off<body.length;off+=chunk){int size=Math.min(chunk,body.length-off);if(chunked)write(socket,Integer.toHexString(size)+"\r\n");socket.getOutputStream().write(body,off,size);if(chunked)write(socket,"\r\n");socket.getOutputStream().flush();}
            if(chunked)write(socket,"0\r\n\r\n");
        })){
            var receiver=new AgentSseReceiver(peer.open(),context());var complete=(AgentSseReceiver.Complete)receiver.receive();
            assertThat(complete.result().answer().orElseThrow().text()).isEqualTo(ANSWER);assertThat(complete.readBytes()).isEqualTo(body.length);
            assertThat(complete.acceptedBytes()).isEqualTo(body.length);assertThat(complete.collector().result()).containsSame(complete.result());
            assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);assertThat(peer.posts).hasValue(1);
        }
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void generatedSixteenMibIsCountedAsEntityBytesAndOneExtraByteStopsReception(boolean overflow)throws Exception {
        try(var peer=new Peer((socket,release)->{
            headers(socket,"Transfer-Encoding: chunked");byte[] buffer=new byte[8192];var source=bodyAtSize(16_777_216L,"\n");int count;
            while((count=source.read(buffer))!=-1){write(socket,Integer.toHexString(count)+"\r\n");socket.getOutputStream().write(buffer,0,count);write(socket,"\r\n");}
            if(overflow){write(socket,"1\r\nx\r\n");awaitPeer(release);}else write(socket,"0\r\n\r\n");
        })){
            var receiver=new AgentSseReceiver(peer.open(),context());var result=receiver.receive();
            assertThat(result.acceptedBytes()).isEqualTo(16_777_216L);assertThat(result.readBytes()).isEqualTo(overflow?16_777_217L:16_777_216L);
            assertThat(result.overflowProbe()).isEqualTo(overflow);
            if(overflow){var failed=(AgentSseReceiver.Incomplete)result;assertThat(failed.fault()).isEqualTo(AgentSseReceiver.Fault.LIMIT_EXCEEDED);assertThat(failed.collector().result()).isEmpty();assertThat(failed.partialAnswer().orElseThrow().text()).isEqualTo("已验证😀");}
            else assertThat(result).isInstanceOf(AgentSseReceiver.Complete.class);
            peer.release.countDown();assertThat(peer.posts).hasValue(1);
        }
    }

    @ParameterizedTest @ValueSource(strings={"natural-fin-without-done","truncated-length","reset"})
    void prematureTransportEndNeverBecomesACompletedExecution(String mode)throws Exception {
        byte[] body=bytes(prefix("\n"));
        try(var peer=new Peer((socket,release)->{
            headers(socket,"Content-Length: "+(mode.equals("natural-fin-without-done")?body.length:body.length+100));
            awaitPeer(release);socket.getOutputStream().write(body);socket.getOutputStream().flush();if(mode.equals("reset"))socket.setSoLinger(true,0);
        })){
            var receiver=new AgentSseReceiver(peer.open(),context());peer.release.countDown();var failure=(AgentSseReceiver.Incomplete)receiver.receive();
            assertThat(failure.fault()).isEqualTo(mode.equals("natural-fin-without-done")?AgentSseReceiver.Fault.MISSING_DONE:AgentSseReceiver.Fault.READ_FAILURE);
            assertThat(failure.collector().result()).isEmpty();failure.partialAnswer().ifPresent(answer->assertThat(answer.text()).isEqualTo("可信前缀😀"));
            assertThat(peer.posts).hasValue(1);
        }
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void externalStopWakesRealBlockedReadAndDoneWithoutEofCannotComplete(boolean sendDone)throws Exception {
        try(var peer=new Peer((socket,release)->{
            headers(socket,"Transfer-Encoding: chunked");
            if(sendDone){byte[] body=bytes(success(false,"\n"));write(socket,Integer.toHexString(body.length)+"\r\n");socket.getOutputStream().write(body);write(socket,"\r\n");}
            awaitPeer(release);
        })){
            var nextRead=new CountDownLatch(1);long expectedBytes=sendDone?bytes(success(false,"\n")).length:0;
            var response=peer.open(raw->new java.io.FilterInputStream(raw){
                long consumed;
                @Override public int read(byte[] b,int o,int n)throws IOException{
                    // 完整实体已交给 Decoder 后再次读取，才证明此时是在等待 EOF，而非首次等数据。
                    if(consumed==expectedBytes)nextRead.countDown();
                    int count=super.read(b,o,n);if(count>0)consumed+=count;return count;
                }
            });
            var receiver=new AgentSseReceiver(response,context());var receive=new FutureTask<>(receiver::receive);var task=new Thread(receive,"receiver-real-tcp-reader");task.start();
            try{
                assertThat(nextRead.await(5,TimeUnit.SECONDS)).isTrue();
                awaitRealRead(task);assertThat(receive.isDone()).isFalse();assertThat(receiver.progress().processingFinished()).isFalse();
                receiver.stop();receiver.stop();var failure=(AgentSseReceiver.Incomplete)receive.get(5,TimeUnit.SECONDS);
                assertThat(failure.fault()).isEqualTo(AgentSseReceiver.Fault.STOPPED);assertThat(failure.collector().result()).isEmpty();
                assertThat(failure.collector().doneReceived()).isEqualTo(sendDone);assertThat(receiver.progress().processingFinished()).isTrue();
                assertThat(receiver.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
            }finally{receiver.stop();peer.release.countDown();task.join(5000);assertThat(task.isAlive()).isFalse();}
            assertThat(peer.posts).hasValue(1);
        }
    }

    interface Reply {void send(Socket socket,CountDownLatch release)throws IOException;}
    static final class Peer implements Closeable {
        final ServerSocket listener;final Thread worker;final CountDownLatch release=new CountDownLatch(1);final AtomicInteger posts=new AtomicInteger();
        volatile Socket active;volatile IOException failure;
        Peer(Reply reply)throws IOException{
            listener=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
            worker=new Thread(()->{
                try(Socket socket=listener.accept()){
                    active=socket;socket.setSoTimeout(30000);var input=new BufferedInputStream(socket.getInputStream());String first=line(input);int length=-1;String header;
                    while(!(header=line(input)).isEmpty()){if(header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))length=Integer.parseInt(header.substring(15).strip());}
                    if(!first.equals("POST /internal/v1/agent/stream HTTP/1.1")||length<0||length>1048576)throw new IOException("Invalid loopback test request");
                    if(input.readNBytes(length).length!=length)throw new EOFException();posts.incrementAndGet();reply.send(socket,release);
                }catch(IOException error){if(!listener.isClosed())failure=error;}finally{active=null;}
            },"receiver-loopback-test");worker.start();
        }
        AgentStreamClient.StreamResponse open(){return open(null);}
        AgentStreamClient.StreamResponse open(java.util.function.UnaryOperator<InputStream> observe){
            String base="http://127.0.0.1:"+listener.getLocalPort();var nativeHttp=new AgentClientConfig().agentHttpClient(base);var http=nativeHttp;
            if(observe!=null){
                http=org.mockito.Mockito.mock(java.net.http.HttpClient.class);
                org.mockito.Mockito.when(http.sendAsync(org.mockito.ArgumentMatchers.any(java.net.http.HttpRequest.class),
                        org.mockito.ArgumentMatchers.<java.net.http.HttpResponse.BodyHandler<AgentStreamClient.WireBody>>any())).thenAnswer(call->{
                    java.net.http.HttpRequest request=call.getArgument(0);java.net.http.HttpResponse.BodyHandler<AgentStreamClient.WireBody> handler=call.getArgument(1);
                    return nativeHttp.sendAsync(request,info->java.net.http.HttpResponse.BodySubscribers.mapping(handler.apply(info),
                            body->body instanceof AgentStreamClient.StreamBody stream?new AgentStreamClient.StreamBody(observe.apply(stream.stream())):body));
                });
            }
            var client=new AgentStreamClient(http,java.net.URI.create(base),auth(),Clock.systemUTC(),new AgentStreamErrorReader(JSON));
            return (AgentStreamClient.StreamResponse)client.newCall(prepared(Instant.now().plusSeconds(180)),grant()).open();
        }
        @Override public void close()throws IOException{
            release.countDown();listener.close();Socket socket=active;if(socket!=null)socket.close();
            try{worker.join(5000);}catch(InterruptedException ignored){Thread.currentThread().interrupt();throw new IOException("Interrupted closing test server");}
            assertThat(worker.isAlive()).isFalse();if(failure!=null)throw new AssertionError("Loopback server failed",failure);
        }
    }
    static String line(InputStream input)throws IOException{var bytes=new ByteArrayOutputStream();int value;while((value=input.read())!=-1){if(value=='\n'){byte[] b=bytes.toByteArray();int count=b.length;if(count>0&&b[count-1]=='\r')count--;return new String(b,0,count,StandardCharsets.US_ASCII);}if(bytes.size()>=8192)throw new IOException("Test header too large");bytes.write(value);}throw new EOFException();}
    static void headers(Socket socket,String length)throws IOException{write(socket,"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nX-Request-ID: "+ID+"\r\n"+length+"\r\n\r\n");}
    static void write(Socket socket,String value)throws IOException{socket.getOutputStream().write(value.getBytes(StandardCharsets.UTF_8));socket.getOutputStream().flush();}
    static void awaitPeer(CountDownLatch latch)throws IOException{try{if(!latch.await(30,TimeUnit.SECONDS))throw new IOException("Loopback coordination timed out");}catch(InterruptedException ignored){Thread.currentThread().interrupt();throw new IOException("Loopback interrupted");}}
    static void awaitRealRead(Thread task){long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(System.nanoTime()<until){if(Arrays.stream(task.getStackTrace()).anyMatch(frame->frame.getClassName().contains("ResponseSubscribers$HttpResponseInputStream")&&frame.getMethodName().equals("current")))return;Thread.yield();}fail("Receiver did not reach actual HTTP InputStream blocking read");}
}
