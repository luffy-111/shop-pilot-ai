package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.regex.Pattern;

@Component
public final class DemoPolicy {
    // 北京地域向量、DeepSeek 高峰未命中候选价。单项向上取整到分，真实计费仍待核验。
    private static final int CHAT_FEN_FLOOR = (32768 * 2 + 512 * 8 + 9999) / 10000;
    private static final int RETRIEVAL_FEN_FLOOR = (8192 + 19999) / 20000;
    private static final Pattern READ = Pattern.compile("/api/(?:v1/(?:users/me|merchants/me|demo/quota|(?:products|orders|knowledge/documents)(?:/[0-9]+)?"
            + "|analytics/(?:sales-summary|top-products|refund-summary)|conversations(?:/[0-9]+/messages)?)"
            + "|v[12]/agent-executions/[0-9]+|v2/conversations/[0-9]+/(?:clarification|executions/by-client-request-id/[A-Za-z0-9_-]+))");
    private final JdbcTemplate db;
    private final long merchant, user;
    private final int questions, chats, tools, seconds, concurrency, dailyChats;
    private final long dailyFen, reserveFen;

    public DemoPolicy(JdbcTemplate db, @Value("${demo.merchant-id:0}") long merchant, @Value("${demo.user-id:0}") long user,
            @Value("${demo.daily-questions:8}") int questions, @Value("${demo.chat-limit:4}") int chats,
            @Value("${demo.tool-limit:2}") int tools, @Value("${demo.seconds:45}") int seconds,
            @Value("${demo.concurrency:2}") int concurrency, @Value("${demo.daily-chats:100}") int dailyChats,
            @Value("${demo.daily-fen:500}") long dailyFen, @Value("${demo.chat-fen:0}") int chatFen,
            @Value("${demo.retrieval-fen:0}") int retrievalFen) {
        if (merchant < 0 || user < 0 || (merchant == 0) != (user == 0) || chats < 1 || chats > 6
                || tools < 1 || tools > 5 || seconds < 1 || seconds > 180 || concurrency < 1
                || questions < 0 || dailyChats < 0 || dailyFen < 0
                || merchant > 0 && (chats > 4 || tools > 2 || seconds > 45 || concurrency > 2
                || questions > 8 || dailyChats > 100 || dailyFen > 500
                || chatFen < CHAT_FEN_FLOOR || retrievalFen < RETRIEVAL_FEN_FLOOR)) {
            throw new IllegalArgumentException("演示身份或预算配置无效");
        }
        this.db = db;
        this.merchant = merchant;
        this.user = user;
        this.questions = questions;
        this.chats = chats;
        this.tools = tools;
        this.seconds = seconds;
        this.concurrency = concurrency;
        this.dailyChats = dailyChats;
        this.dailyFen = dailyFen;
        this.reserveFen = (long) chats * chatFen + retrievalFen;
    }

    public void authorize(LoginPrincipal principal, String method, String path) {
        var actor = principal.user();
        boolean named = principal.demoMerchant() && "demo".equalsIgnoreCase(actor.username());
        boolean owner = merchant > 0 && Long.toString(merchant).equals(actor.merchantId());
        boolean account = user > 0 && Long.toString(user).equals(actor.id());
        if (!named && !owner && !account) return;
        boolean allowed = "GET".equals(method) && READ.matcher(path).matches()
                || "POST".equals(method) && (path.equals("/api/v1/conversations")
                || path.equals("/api/v1/chat/stream") || path.equals("/api/v2/chat/stream"));
        if (!(named && owner && account && "MERCHANT_ADMIN".equals(actor.role()) && allowed)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
    }

    // 在执行事务首次一致性读前锁住唯一演示商家，串行化不同会话的额度判定。
    boolean lock(ExecutionIdentity actor) {
        if (merchant != actor.merchantId() && user != actor.userId()) return false;
        if (merchant != actor.merchantId() || user != actor.userId()
                || db.queryForObject("SELECT id FROM merchant WHERE id=? AND merchant_code='SHOPPILOT_DEMO' FOR UPDATE",
                Long.class, merchant) != merchant) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        return true;
    }

    Instant deadline(Instant now) {
        LocalDate day = day(now);
        long[] totals = db.queryForObject("""
                SELECT COUNT(*), COALESCE(SUM(chat_calls),0), COALESCE(SUM(cost_fen),0)
                FROM demo_reservation WHERE merchant_id=? AND user_id=? AND day_cn=?
                """, (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}, merchant, user, day);
        long active = db.queryForObject("""
                SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND user_id=? AND status='RUNNING'
                """, Long.class, merchant, user);
        if (totals[0] >= questions || totals[1] > dailyChats - chats || totals[2] > dailyFen - reserveFen
                || active >= concurrency) throw new BusinessException(ErrorCode.RATE_LIMITED);
        return now.plusSeconds(seconds);
    }

    void reserve(long execution, Instant now) {
        if (db.update("INSERT INTO demo_reservation (execution_id,merchant_id,user_id,day_cn,chat_calls,tool_calls,cost_fen) VALUES (?,?,?,?,?,?,?)",
                execution, merchant, user, day(now), chats, tools, reserveFen) != 1) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    public record Limits(int chats, int tools) {}

    public record QuotaSnapshot(LocalDate businessDate, int dailyQuestionsLimit, long usedQuestions, int remainingQuestions) {}

    public boolean isBoundDemo(LoginPrincipal principal) {
        if (principal == null || merchant <= 0 || user <= 0) return false;
        var actor = principal.user();
        return principal.demoMerchant()
                && "demo".equalsIgnoreCase(actor.username())
                && Long.toString(merchant).equals(actor.merchantId())
                && Long.toString(user).equals(actor.id())
                && "MERCHANT_ADMIN".equals(actor.role());
    }

    /** 只读查询当日共享提问预留快照；不加锁、不写预留、不暴露其他访客或内部计费明细。 */
    public QuotaSnapshot readDailyQuestionQuota(LoginPrincipal principal, Instant now) {
        if (!isBoundDemo(principal)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        LocalDate day = day(now);
        Long count = db.queryForObject(
                "SELECT COUNT(*) FROM demo_reservation WHERE merchant_id=? AND user_id=? AND day_cn=?",
                Long.class, merchant, user, day);
        long used = count == null ? 0L : Math.max(0L, count);
        int remaining = (int) Math.max(0L, (long) questions - used);
        return new QuotaSnapshot(day, questions, used, remaining);
    }

    Limits limits(long merchantId, long userId, long execution) {
        if (merchantId != merchant && userId != user) return null;
        if (merchantId != merchant || userId != user) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        return db.queryForObject("SELECT chat_calls,tool_calls FROM demo_reservation WHERE merchant_id=? AND user_id=? AND execution_id=?",
                (rs, i) -> new Limits(rs.getInt(1), rs.getInt(2)), merchant, user, execution);
    }

    private static LocalDate day(Instant now) {
        return now.atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
    }
}
