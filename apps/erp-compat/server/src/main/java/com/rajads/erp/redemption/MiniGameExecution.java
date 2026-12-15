package com.rajads.erp.redemption;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;

/** A worker may authorize a single exact request under its current issue lease.
 * No browser credentials or reusable service tokens are stored or forwarded. */
public final class MiniGameExecution {
    private static final ThreadLocal<MiniGameExecution> ACTIVE = new ThreadLocal<>();
    final String job, lease;
    final long actor, accountId, marketId;
    final String kind;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final UnifiedRedemptionRemoteExecutorClient client;
    private CompatibilityRemoteRegistry cached;

    MiniGameExecution(MiniGameWorker.Job lane, JdbcTemplate db,
                      PlatformTransactionManager manager, UnifiedRedemptionRemoteExecutorClient client) {
        job = lane.id();
        lease = lane.lease();
        actor = lane.actor();
        accountId = lane.account();
        marketId = lane.market();
        kind = lane.kind();
        this.db = db;
        this.client = client;
        tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    static boolean eligible(CompatibilityRemoteRegistry.Connection c, long market, String kind) {
        String operation = "CREATE".equals(kind) ? "ERP_REDEMPTION_CREATE" : "ERP_REDEMPTION_DELETE";
        return c.id() != null && Long.valueOf(market).equals(c.marketId()) && c.enabled()
                && c.marketEnabled() && c.hasPassword() && c.capabilities()!=null
                && Boolean.TRUE.equals(c.capabilities().get(operation))
                && Boolean.TRUE.equals(c.capabilities().get("ERP_REMOTE_CHECK"));
    }

    boolean permits(CompatibilityRemoteRegistry.Connection c) {
        return Long.valueOf(accountId).equals(c.id()) && eligible(c,marketId,kind);
    }

    static MiniGameExecution current() { return ACTIVE.get(); }
    public static Long actorId() { return current() == null ? null : current().actor; }

    void run(Runnable step) {
        ACTIVE.set(this);
        try { step.run(); } finally { ACTIVE.remove(); }
    }

    CompatibilityRemoteRegistry registry() {
        if (cached == null) cached = client.gameRegistry();
        return cached;
    }

    String authorize(ObjectMapper mapper, String action, Object payload) throws java.io.IOException {
        var body = mapper.writeValueAsString(Map.of("nonce", UUID.randomUUID().toString(),
                "job", job, "action", action, "payload", payload));
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        tx.executeWithoutResult(s -> {
            if (db.update("""
                update erp_compat_game_jobs set request_hash=?
                where id=? and lease_id=? and state='RUNNING' and lease_until>current_timestamp
                """, hash, job, lease) != 1) throw new IllegalStateException("后台执行已失效");
        });
        return body;
    }
}
