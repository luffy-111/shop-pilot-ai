package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.config.AgentClientConfig;
import org.junit.jupiter.api.Test;

import java.io.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.agent.client.AgentStreamClientTests.*;
import static org.assertj.core.api.Assertions.*;

class AgentStreamClientTcpTests {
    @Test void realWirePreservesExactEntityHeadersContentLengthAndNeverWaitsForFirstSseFrame() throws Exception {
        try(var peer=new Peer((socket,request,release)->{
            write(socket,"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nX-Request-ID: "+ID+"\r\nTransfer-Encoding: chunked\r\n\r\n");
            release.await(15,TimeUnit.SECONDS);write(socket,"0\r\n\r\n");
        })){
            var prepared=prepared(Instant.now().plusSeconds(180));var call=peer.client().newCall(prepared,grant());
            var future=CompletableFuture.supplyAsync(call::open);var stream=(AgentStreamClient.StreamResponse)future.get(5,TimeUnit.SECONDS);
            assertThat(peer.received.await(5,TimeUnit.SECONDS)).isTrue();var request=peer.request;
            assertThat(request.line).isEqualTo("POST /internal/v1/agent/stream HTTP/1.1");assertThat(request.body).isEqualTo(prepared.body());
            assertThat(request.headers.get("content-length")).containsExactly(Integer.toString(prepared.body().length));
            assertThat(request.headers.get("content-type")).containsExactly("application/json; charset=utf-8");assertThat(request.headers.get("accept")).containsExactly("text/event-stream");
            assertThat(request.headers.get("x-service-key")).containsExactly(KEY);assertThat(request.headers.get("x-execution-grant")).containsExactly(GRANT);assertThat(request.headers.get("x-request-id")).containsExactly(ID);
            assertThat(request.headers).doesNotContainKeys("authorization","cookie");assertThat(call.bodySubscriptions()).isEqualTo(1);
            peer.release.countDown();assertThat(stream.body().read()).isEqualTo(-1);stream.close();assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);peer.assertOnePost();
        }
    }

    @Test void completePostWithLostResponseNeverCreatesSecondConnectionPostOrGrantPublication() throws Exception {
        try(var peer=new Peer((socket,request,release)->{})){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());var result=call.open();
            assertThat(result).isInstanceOf(AgentStreamClient.Failure.class);assertThat(call.bodySubscriptions()).isEqualTo(1);peer.assertOnePost();
        }
    }

    @Test void redirectIsNotFollowedAndCannotReplayGrant() throws Exception {
        try(var peer=new Peer((socket,request,release)->write(socket,"HTTP/1.1 307 Temporary Redirect\r\nLocation: /again\r\nContent-Length: 0\r\n\r\n"))){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());assertFailure(call.open(),AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR);
            assertThat(call.bodySubscriptions()).isEqualTo(1);peer.assertOnePost();
        }
    }

    @Test void actualDelayedHeadersConsumeTenSecondHeaderBudgetWithoutBeingCalledConnectTimeout() throws Exception {
        try(var peer=new Peer((socket,request,release)->{release.await(15,TimeUnit.SECONDS);})){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());
            assertThat(call.open()).isInstanceOf(AgentStreamClient.HeaderTimeout.class);assertThat(call.bodySubscriptions()).isEqualTo(1);peer.assertOnePost();
        }
    }

    @Test void realErrorBodyIsIncrementalUtf8ValidatedAndClosed() throws Exception {
        byte[] body=AgentStreamErrorReaderTests.payload("PARAM_INVALID","中文😀");
        try(var peer=new Peer((socket,request,release)->{
            write(socket,"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nX-Request-ID: "+AgentStreamErrorReaderTests.TRACE+"\r\nContent-Length: "+body.length+"\r\n\r\n");
            for(byte value:body){socket.getOutputStream().write(value);socket.getOutputStream().flush();}
        })){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());var rejected=(AgentStreamClient.Failure)call.open();assertThat(rejected.kind()).isEqualTo(AgentStreamClient.FailureKind.REJECTED);
            assertThat(rejected.rejection().requestId()).isEqualTo(AgentStreamErrorReaderTests.TRACE);assertThat(call.cleanup()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);peer.assertOnePost();
        }
    }

    @Test void truncatedErrorResponseIsReadFailureRatherThanTrustedRejection() throws Exception {
        try(var peer=new Peer((socket,request,release)->write(socket,"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nX-Request-ID: "+ID+"\r\nContent-Length: 1000\r\n\r\n{\"code\":"))){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());assertFailure(call.open(),AgentStreamClient.FailureKind.READ_INTERRUPTED);peer.assertOnePost();
        }
    }

    @Test void chunkedErrorOverLimitCannotBeTrustedEvenWithoutContentLength() throws Exception {
        byte[] body=Arrays.copyOf(AgentStreamErrorReaderTests.payload("PARAM_INVALID","safe"),32769);
        try(var peer=new Peer((socket,request,release)->{
            write(socket,"HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nX-Request-ID: "+ID+"\r\nTransfer-Encoding: chunked\r\n\r\n8001\r\n");
            socket.getOutputStream().write(body);socket.getOutputStream().flush();
        })){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());assertFailure(call.open(),AgentStreamClient.FailureKind.INVALID_ERROR_ENVELOPE);peer.assertOnePost();
        }
    }

    @Test void sseReadFailureAfterHandoffIsSanitizedAndDoesNotBecomeAnExecutionResult() throws Exception {
        try(var peer=new Peer((socket,request,release)->write(socket,"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nX-Request-ID: "+ID+"\r\nContent-Length: 20\r\n\r\nshort"))){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());var stream=(AgentStreamClient.StreamResponse)call.open();
            assertThatThrownBy(()->stream.body().readAllBytes()).isInstanceOf(IOException.class).hasNoCause().hasMessage("Agent response read interrupted");stream.close();peer.assertOnePost();
        }
    }

    @Test void cancellationWhileHeadersArePendingDoesNotTurnLateResponseIntoHandoff() throws Exception {
        try(var peer=new Peer((socket,request,release)->{release.await(15,TimeUnit.SECONDS);write(socket,"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nX-Request-ID: "+ID+"\r\nContent-Length: 0\r\n\r\n");})){
            var call=peer.client().newCall(prepared(Instant.now().plusSeconds(180)),grant());var result=CompletableFuture.supplyAsync(call::open);
            assertThat(peer.received.await(5,TimeUnit.SECONDS)).isTrue();call.cancel();peer.release.countDown();assertFailure(result.get(5,TimeUnit.SECONDS),AgentStreamClient.FailureKind.CANCELLED);peer.assertOnePost();
        }
    }

    @Test void connectionRefusedIsNotHeaderTimeoutAndDoesNotPublishBodyTwice() throws Exception {
        int port;try(var reserved=new ServerSocket(0,1,InetAddress.getLoopbackAddress())){port=reserved.getLocalPort();}
        String origin="http://127.0.0.1:"+port;var http=new AgentClientConfig().agentHttpClient(origin);
        var client=new AgentStreamClient(http,URI.create(origin),auth(),Clock.systemUTC(),new AgentStreamErrorReader(JSON));
        var call=client.newCall(prepared(Instant.now().plusSeconds(180)),grant());assertFailure(call.open(),AgentStreamClient.FailureKind.CONNECTION_FAILURE);assertThat(call.bodySubscriptions()).isLessThanOrEqualTo(1);
    }

    interface Reply {void respond(Socket socket,Request request,CountDownLatch release)throws Exception;}
    record Request(String line,Map<String,List<String>> headers,byte[] body){}
    static class Peer implements AutoCloseable {
        final ServerSocket server;final Thread worker;final CountDownLatch received=new CountDownLatch(1),release=new CountDownLatch(1);
        final AtomicInteger connections=new AtomicInteger(),posts=new AtomicInteger(),grants=new AtomicInteger();volatile Request request;volatile Socket active;volatile Throwable failure;
        Peer(Reply reply)throws IOException {
            server=new ServerSocket(0,8,InetAddress.getByName("127.0.0.1"));
            worker=new Thread(()->{while(!server.isClosed()){try(Socket socket=server.accept()){
                active=socket;connections.incrementAndGet();socket.setSoTimeout(15000);var input=new BufferedInputStream(socket.getInputStream());String first=line(input);
                var headers=new LinkedHashMap<String,List<String>>();String value;while(!(value=line(input)).isEmpty()){int colon=value.indexOf(':');if(colon<0)throw new IOException("invalid test header");headers.computeIfAbsent(value.substring(0,colon).toLowerCase(Locale.ROOT),k->new ArrayList<>()).add(value.substring(colon+1).strip());}
                int length=Integer.parseInt(headers.get("content-length").get(0));if(length>1048576)throw new IOException("test body exceeds budget");byte[] bytes=input.readNBytes(length);if(bytes.length!=length)throw new EOFException();
                request=new Request(first,headers,bytes);if(first.startsWith("POST "))posts.incrementAndGet();grants.addAndGet(headers.getOrDefault("x-execution-grant",List.of()).size());received.countDown();reply.respond(socket,request,release);
            }catch(Exception error){if(!server.isClosed()&&!(error instanceof SocketException))failure=error;}finally{active=null;}}},"j01-loopback-test");worker.start();
        }
        AgentStreamClient client(){String origin="http://127.0.0.1:"+server.getLocalPort();HttpClient http=new AgentClientConfig().agentHttpClient(origin);return new AgentStreamClient(http,URI.create(origin),auth(),Clock.systemUTC(),new AgentStreamErrorReader(JSON));}
        void assertOnePost()throws Exception {assertThat(received.await(5,TimeUnit.SECONDS)).isTrue();assertThat(connections).hasValue(1);assertThat(posts).hasValue(1);assertThat(grants).hasValue(1);}
        public void close()throws Exception{release.countDown();server.close();var socket=active;if(socket!=null)socket.close();worker.join(5000);assertThat(worker.isAlive()).isFalse();if(failure!=null)throw new AssertionError("Loopback fixture failed",failure);}
    }
    static String line(InputStream input)throws IOException{var bytes=new ByteArrayOutputStream();int b;while((b=input.read())!=-1){if(b=='\n'){byte[] value=bytes.toByteArray();int size=value.length;if(size>0&&value[size-1]=='\r')size--;return new String(value,0,size,StandardCharsets.US_ASCII);}if(bytes.size()>=8192)throw new IOException("test header limit");bytes.write(b);}throw new EOFException();}
    static void write(Socket socket,String value)throws IOException{socket.getOutputStream().write(value.getBytes(StandardCharsets.UTF_8));socket.getOutputStream().flush();}
}
