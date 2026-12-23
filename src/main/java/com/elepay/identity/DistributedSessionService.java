package com.elepay.identity;

import com.elepay.common.RuntimeMode;
import com.elepay.common.ApiException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Distributed Session Management (Algorithm 082 / Domain 15).
 * Coordinates user session lifecycle across instances using Redis with PostgreSQL fallback.
 */
@Service
public class DistributedSessionService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DistributedSessionService.class);
    private static final String REDIS_PREFIX = "elepay:session:";
    private static final String REDIS_USER_PREFIX = "elepay:user_sessions:";
    private static final String REDIS_REVOKED_JTI_PREFIX = "elepay:revoked:jti:";
    private static final String REDIS_REVOKED_USER_PREFIX = "elepay:revoked:user:";
    private static final Duration DEFAULT_REVOCATION_TTL = Duration.ofHours(24);

    private final JdbcClient db;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final boolean requireRedis;
    private final Duration defaultRevocationTtl;
    private final Duration persistedRevocationCacheTtl;
    private static final int MAX_LOCAL_ENTRIES = 10_000;
    private final ConcurrentHashMap<String, UserSession> memorySessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> revokedJtis = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> revokedUsersBefore = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong nextLocalPruneMillis = new java.util.concurrent.atomic.AtomicLong(0L);

    private void putBoundedSession(String sessionId, UserSession session) {
        if (redisTemplate != null && db != null) {
            return; // Authoritative state lives in Redis + PostgreSQL; do not leak sessions into JVM heap.
        }
        if (memorySessions.size() >= MAX_LOCAL_ENTRIES) {
            pruneLocalMaps();
        }
        if (memorySessions.size() < MAX_LOCAL_ENTRIES) {
            memorySessions.put(sessionId, session);
        }
    }

    private void putBoundedRevokedJti(String jti, Instant expiresAt) {
        if (redisTemplate != null && db != null) {
            return;
        }
        if (revokedJtis.size() >= MAX_LOCAL_ENTRIES) {
            pruneLocalMaps();
        }
        if (revokedJtis.size() < MAX_LOCAL_ENTRIES) {
            revokedJtis.put(jti, expiresAt);
        }
    }

    private void putBoundedRevokedUser(String userKey, Instant revokedAt) {
        if (redisTemplate != null && db != null) {
            return;
        }
        if (revokedUsersBefore.size() >= MAX_LOCAL_ENTRIES) {
            pruneLocalMaps();
        }
        if (revokedUsersBefore.size() < MAX_LOCAL_ENTRIES) {
            revokedUsersBefore.put(userKey, revokedAt);
        }
    }

    private void pruneLocalMaps() {
        long nowMs = System.currentTimeMillis();
        long next = nextLocalPruneMillis.get();
        if (nowMs < next || !nextLocalPruneMillis.compareAndSet(next, nowMs + 5_000L)) {
            return;
        }
        Instant now = Instant.ofEpochMilli(nowMs);
        memorySessions.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now) || e.getValue().revoked());
        revokedJtis.entrySet().removeIf(e -> e.getValue().isBefore(now));
        Instant cutoff = now.minus(defaultRevocationTtl);
        revokedUsersBefore.entrySet().removeIf(e -> e.getValue().isBefore(cutoff));
    }

    public record UserSession(
            String sessionId,
            String userId,
            Instant createdAt,
            Instant expiresAt,
            Instant lastAccessedAt,
            Map<String, Object> attributes,
            boolean revoked
    ) {}

    public DistributedSessionService(
            JdbcClient db,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        this(db, redisTemplate, objectMapper, true, DEFAULT_REVOCATION_TTL, PERSISTED_REVOCATION_CACHE);
    }

    @Autowired
    public DistributedSessionService(
            JdbcClient db,
            @Autowired(required = false) StringRedisTemplate redisTemplate,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Autowired(required = false) Environment env,
            @Value("${elepay.rate-limits.shared-required:false}") boolean sharedRequired,
            @Value("${elepay.sessions.default-revocation-ttl-seconds:86400}") long defaultRevocationTtlSeconds,
            @Value("${elepay.sessions.revocation-cache-ttl-seconds:15}") long revocationCacheTtlSeconds) {
        this(db, redisTemplate, objectMapper,
                sharedRequired || RuntimeMode.isProduction(env),
                Duration.ofSeconds(Math.max(60L, defaultRevocationTtlSeconds)),
                Duration.ofSeconds(Math.max(1L, revocationCacheTtlSeconds)));
    }

    private DistributedSessionService(
            JdbcClient db,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            boolean requireRedis,
            Duration defaultRevocationTtl,
            Duration persistedRevocationCacheTtl) {
        this.db = db;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.requireRedis = requireRedis;
        this.defaultRevocationTtl = defaultRevocationTtl;
        this.persistedRevocationCacheTtl = persistedRevocationCacheTtl;
    }

    @Transactional
    public UserSession createSession(String userId, Map<String, Object> attributes, Duration ttl) {
        String sessionId = "sess_" + UUID.randomUUID().toString().replace("-", "");
        Instant now = Instant.now();
        Instant expiresAt = now.plus(ttl);
        Map<String, Object> attrs = attributes != null ? new HashMap<>(attributes) : new HashMap<>();

        UserSession session = new UserSession(sessionId, userId, now, expiresAt, now, attrs, false);

        // 1. In-memory (bounded fallback only when Redis+DB are not both configured)
        putBoundedSession(sessionId, session);

        // 2. Redis
        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(session);
                redisTemplate.opsForValue().set(REDIS_PREFIX + sessionId, json, ttl);
                redisTemplate.opsForSet().add(REDIS_USER_PREFIX + userId, sessionId);
                redisTemplate.expire(REDIS_USER_PREFIX + userId, ttl.multipliedBy(2));
            } catch (Exception e) {
                if (requireRedis) {
                    throw new IllegalStateException("Failed to store session in Redis", e);
                }
            }
        }

        // 3. PostgreSQL
        if (db != null) {
            try {
                String attrJson = objectMapper.writeValueAsString(attrs);
                db.sql("""
                        INSERT INTO user_session (session_id, user_id, created_at, expires_at, last_accessed_at, attributes, revoked)
                        VALUES (:sid, :uid, :cat, :eat, :lat, :attr::jsonb, false)
                        """)
                        .param("sid", sessionId)
                        .param("uid", userId)
                        .param("cat", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                        .param("eat", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                        .param("lat", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                        .param("attr", attrJson)
                        .update();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to persist session in PostgreSQL", e);
            }
        }

        return session;
    }

    public Optional<UserSession> getSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();

        // 1. Try Redis
        if (redisTemplate != null) {
            try {
                String json = redisTemplate.opsForValue().get(REDIS_PREFIX + sessionId);
                if (json != null) {
                    UserSession session = objectMapper.readValue(json, UserSession.class);
                    if (!session.revoked() && session.expiresAt().isAfter(Instant.now())) {
                        return Optional.of(session);
                    }
                    return Optional.empty();
                }
            } catch (Exception ignored) {}
        }

        // 2. Try Memory
        UserSession mem = memorySessions.get(sessionId);
        if (mem != null) {
            if (!mem.revoked() && mem.expiresAt().isAfter(Instant.now())) {
                return Optional.of(mem);
            }
            memorySessions.remove(sessionId);
            return Optional.empty();
        }

        // 3. Try PostgreSQL
        if (db != null) {
            try {
                return db.sql("""
                        SELECT session_id, user_id, created_at, expires_at, last_accessed_at, attributes::text, revoked
                        FROM user_session
                        WHERE session_id = :sid AND revoked = false AND expires_at > now()
                        """)
                        .param("sid", sessionId)
                        .query((rs, i) -> {
                            try {
                                Map<String, Object> attrs = rs.getString(6) != null
                                        ? objectMapper.readValue(rs.getString(6), new TypeReference<Map<String, Object>>() {})
                                        : Map.of();
                                return new UserSession(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getObject(3, OffsetDateTime.class).toInstant(),
                                        rs.getObject(4, OffsetDateTime.class).toInstant(),
                                        rs.getObject(5, OffsetDateTime.class).toInstant(),
                                        attrs,
                                        rs.getBoolean(7)
                                );
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }).optional();
            } catch (Exception ignored) {}
        }

        return Optional.empty();
    }

    public boolean touchSession(String sessionId, Duration ttl) {
        Optional<UserSession> existing = getSession(sessionId);
        if (existing.isEmpty()) return false;

        UserSession current = existing.get();
        Instant now = Instant.now();
        Instant newExpiry = now.plus(ttl);
        UserSession updated = new UserSession(
                current.sessionId(), current.userId(), current.createdAt(), newExpiry, now, current.attributes(), false
        );

        putBoundedSession(sessionId, updated);

        if (redisTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(updated);
                redisTemplate.opsForValue().set(REDIS_PREFIX + sessionId, json, ttl);
            } catch (Exception ignored) {}
        }

        if (db != null) {
            try {
                db.sql("""
                        UPDATE user_session
                        SET last_accessed_at = :lat, expires_at = :eat
                        WHERE session_id = :sid AND revoked = false
                        """)
                        .param("lat", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                        .param("eat", OffsetDateTime.ofInstant(newExpiry, ZoneOffset.UTC))
                        .param("sid", sessionId)
                        .update();
            } catch (Exception ignored) {}
        }

        return true;
    }

    @Transactional
    public void revokeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        memorySessions.remove(sessionId);
        putBoundedRevokedJti(sessionId, Instant.now().plus(defaultRevocationTtl));

        if (redisTemplate != null) {
            try {
                redisTemplate.delete(REDIS_PREFIX + sessionId);
                redisTemplate.opsForValue().set(REDIS_REVOKED_JTI_PREFIX + sessionId, "1", defaultRevocationTtl);
            } catch (Exception e) {
                if (requireRedis) {
                    throw new IllegalStateException("Failed to revoke session in Redis", e);
                }
            }
        }

        if (db != null) {
            try {
                db.sql("UPDATE user_session SET revoked = true WHERE session_id = :sid")
                        .param("sid", sessionId)
                        .update();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to revoke session in PostgreSQL", e);
            }
        }
    }

    @Transactional
    public void revokeAllSessionsForUser(String userId) {
        if (userId == null || userId.isBlank()) return;

        if (!memorySessions.isEmpty()) {
            memorySessions.entrySet().removeIf(e -> userId.equals(e.getValue().userId()));
        }
        Instant now = Instant.now();
        putBoundedRevokedUser(userId, now);

        if (redisTemplate != null) {
            try {
                Set<String> sessionIds = redisTemplate.opsForSet().members(REDIS_USER_PREFIX + userId);
                if (sessionIds != null && !sessionIds.isEmpty()) {
                    List<String> keys = sessionIds.stream().map(sid -> REDIS_PREFIX + sid).toList();
                    redisTemplate.delete(keys);
                    redisTemplate.delete(REDIS_USER_PREFIX + userId);
                }
                redisTemplate.opsForValue().set(REDIS_REVOKED_USER_PREFIX + userId, String.valueOf(now.toEpochMilli()), defaultRevocationTtl);
            } catch (Exception e) {
                if (requireRedis) {
                    throw new IllegalStateException("Failed to revoke user sessions in Redis", e);
                }
            }
        }

        if (db != null) {
            try {
                db.sql("UPDATE user_session SET revoked = true WHERE user_id = :uid")
                        .param("uid", userId)
                        .update();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to revoke user sessions in PostgreSQL", e);
            }
            persistUserRevocation(userId, now);
        }
    }

    /** Revokes a specific JWT by its {@code jti} claim. */
    @Transactional
    public void revokeToken(String jti, Duration ttl) {
        if (jti == null || jti.isBlank()) return;
        Duration effectiveTtl = (ttl != null && !ttl.isNegative() && !ttl.isZero()) ? ttl : defaultRevocationTtl;
        memorySessions.remove(jti);
        putBoundedRevokedJti(jti, Instant.now().plus(effectiveTtl));

        if (redisTemplate != null) {
            try {
                redisTemplate.delete(REDIS_PREFIX + jti);
                redisTemplate.opsForValue().set(REDIS_REVOKED_JTI_PREFIX + jti, "1", effectiveTtl);
            } catch (Exception e) {
                if (requireRedis) {
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                            "revocation_store_unavailable",
                            "Failed to revoke token in Redis");
                }
            }
        }
        if (db != null) {
            try {
                int updated = db.sql("UPDATE user_session SET revoked = true WHERE session_id = :sid")
                        .param("sid", jti)
                        .update();
                if (updated == 0 && !jti.startsWith("sess_")) {
                    persistUserRevocation("jti:" + jti, Instant.now().plus(effectiveTtl));
                }
            } catch (Exception e) {
                if (!jti.startsWith("sess_")) {
                    log.warn("Failed to persist single-token revocation for {}: {}", jti, e.getMessage());
                    if (requireRedis) {
                        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                                "revocation_store_unavailable",
                                "Failed to persist token revocation");
                    }
                }
            }
        }
    }

    /** Revokes all active sessions and tokens for a user (by userId and optional subject/email). */
    @Transactional
    public void revokeAllForUser(String userId, String subject) {
        Instant now = Instant.now();
        if (userId != null && !userId.isBlank()) {
            revokeAllSessionsForUser(userId);
        }
        if (subject != null && !subject.isBlank() && !subject.equals(userId)) {
            String normalized = subject.trim().toLowerCase(Locale.ROOT);
            putBoundedRevokedUser(normalized, now);
            if (db != null) persistUserRevocation(normalized, now);
            if (redisTemplate != null) {
                try {
                    redisTemplate.opsForValue().set(
                            REDIS_REVOKED_USER_PREFIX + normalized,
                            String.valueOf(now.toEpochMilli()),
                            defaultRevocationTtl);
                } catch (Exception e) {
                    if (requireRedis) {
                        throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                                "revocation_store_unavailable",
                                "Failed to revoke user sessions in Redis");
                    }
                }
            }
        }
    }

    /**
     * Checks whether a JWT (identified by {@code jti}, {@code userId}, {@code subject}, and {@code issuedAt})
     * has been revoked via logout, suspension, role downgrade, or password reset.
     */
    public boolean isTokenRevoked(String jti, String userId, String subject, Instant issuedAt) {
        Instant now = Instant.now();
        Instant effectiveIssuedAt = issuedAt;
        if (jti != null && !jti.isBlank()) {
            Instant memExp = revokedJtis.get(jti);
            if (memExp != null) {
                if (memExp.isAfter(now)) {
                    return true;
                }
                revokedJtis.remove(jti);
            }
            if (redisTemplate != null) {
                try {
                    if (Boolean.TRUE.equals(redisTemplate.hasKey(REDIS_REVOKED_JTI_PREFIX + jti))) {
                        return true;
                    }
                } catch (Exception e) {
                    if (requireRedis) {
                        return true;
                    }
                }
            }
            if (jti.startsWith("sess_")) {
                boolean resolvedFromDb = false;
                if (db != null) {
                    try {
                        record SessionState(boolean revoked, Instant createdAt) {}
                        Optional<SessionState> row = db.sql(
                                "SELECT revoked, created_at FROM user_session WHERE session_id = :sid")
                                .param("sid", jti)
                                .query((rs, i) -> new SessionState(
                                        rs.getBoolean(1),
                                        rs.getObject(2, OffsetDateTime.class).toInstant()))
                                .optional();
                        if (row.isPresent()) {
                            resolvedFromDb = true;
                            if (row.get().revoked()) {
                                memorySessions.remove(jti);
                                return true;
                            }
                            effectiveIssuedAt = row.get().createdAt();
                        }
                    } catch (Exception e) {
                        log.warn("Session revocation lookup failed for {}: {}", jti, e.getMessage());
                        // Production fails closed: an unreadable revocation record must not admit a revoked session.
                        if (requireRedis) return true;
                    }
                }
                if (!resolvedFromDb) {
                    UserSession activeMem = memorySessions.get(jti);
                    if (activeMem != null) {
                        if (activeMem.revoked()) {
                            return true;
                        }
                        effectiveIssuedAt = activeMem.createdAt();
                    }
                }
            } else if (db != null) {
                Instant persistedExp = persistedRevocation("jti:" + jti);
                if (persistedExp != null && persistedExp.isAfter(now)) {
                    return true;
                }
            }
        }

        if (isUserRevokedAt(userId, effectiveIssuedAt)) {
            return true;
        }
        if (subject != null && !subject.isBlank()) {
            if (isUserRevokedAt(subject.trim().toLowerCase(Locale.ROOT), effectiveIssuedAt)) {
                return true;
            }
        }
        return false;
    }

    private boolean isUserRevokedAt(String key, Instant issuedAt) {
        if (key == null || key.isBlank()) return false;
        Instant localTs = revokedUsersBefore.get(key);
        Instant redisTs = null;
        if (redisTemplate != null) {
            try {
                String raw = redisTemplate.opsForValue().get(REDIS_REVOKED_USER_PREFIX + key);
                if (raw != null && !raw.isBlank()) {
                    redisTs = Instant.ofEpochMilli(Long.parseLong(raw.trim()));
                }
            } catch (Exception e) {
                if (requireRedis) {
                    return true;
                }
            }
        }
        Instant revokedBefore = localTs;
        if (redisTs != null && (revokedBefore == null || redisTs.isAfter(revokedBefore))) {
            revokedBefore = redisTs;
            putBoundedRevokedUser(key, redisTs);
        }
        Instant dbTs = persistedRevocation(key);
        if (dbTs != null && (revokedBefore == null || dbTs.isAfter(revokedBefore))) {
            revokedBefore = dbTs;
            putBoundedRevokedUser(key, dbTs);
        }
        if (revokedBefore == null) {
            return false;
        }
        // JWT iat has 1-second resolution; treat tokens issued at or before the revocation second as revoked.
        return issuedAt == null || !issuedAt.isAfter(revokedBefore);
    }

    // ---- durable user-level revocation (bug-hunt II, S1) ------------------------------------------

    private static final Duration PERSISTED_REVOCATION_CACHE = Duration.ofSeconds(15);
    private record CachedRevocation(Instant revokedBefore, Instant fetchedAt) {}
    private final Map<String, CachedRevocation> persistedRevocations = new java.util.concurrent.ConcurrentHashMap<>();

    /** Records "every token issued before {@code at} is revoked" for a user id or subject, in Postgres. */
    private void persistUserRevocation(String key, Instant at) {
        db.sql("""
                INSERT INTO auth_token_revocation (subject_key, revoked_before) VALUES (:k, :t)
                ON CONFLICT (subject_key) DO UPDATE
                SET revoked_before = GREATEST(auth_token_revocation.revoked_before, EXCLUDED.revoked_before),
                    updated_at = now()""")
                .param("k", key).param("t", OffsetDateTime.ofInstant(at, ZoneOffset.UTC)).update();
        persistedRevocations.put(key, new CachedRevocation(at, Instant.now()));
    }

    /**
     * The durable revocation time for a key, cached briefly per instance so a request does not always hit the
     * database. Survives Redis restarts and applies on every instance.
     */
    private Instant persistedRevocation(String key) {
        if (db == null) return null;
        Instant now = Instant.now();
        CachedRevocation cached = persistedRevocations.get(key);
        if (cached != null && cached.fetchedAt().plus(persistedRevocationCacheTtl).isAfter(now)) {
            return cached.revokedBefore();
        }
        try {
            Instant value = db.sql("SELECT revoked_before FROM auth_token_revocation WHERE subject_key = :k")
                    .param("k", key).query(OffsetDateTime.class).optional().map(OffsetDateTime::toInstant).orElse(null);
            if (persistedRevocations.size() > 50_000) persistedRevocations.clear();
            persistedRevocations.put(key, new CachedRevocation(value, now));
            return value;
        } catch (Exception e) {
            log.warn("Token revocation lookup failed for {}: {}", key, e.getMessage());
            // Production fails closed (treat everything as revoked); elsewhere fall back to memory/Redis.
            return requireRedis ? Instant.now().plusSeconds(1) : null;
        }
    }

    private com.elepay.common.ScheduledJobLock jobLock;
    private int sessionRetentionDays = 7;

    @Autowired(required = false)
    void setSessionCleanupConfig(
            @Value("${elepay.sessions.retention-days:7}") int retentionDays,
            @Autowired(required = false) com.elepay.common.ScheduledJobLock jobLock) {
        this.sessionRetentionDays = Math.max(1, retentionDays);
        this.jobLock = jobLock;
    }

    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${elepay.sessions.cleanup-ms:900000}",
            initialDelayString = "${elepay.sessions.cleanup-ms:900000}")
    void pruneExpiredSessions() {
        if (db == null) return;
        if (jobLock != null) {
            jobLock.runIfLeader("user-session-cleanup", this::pruneExpiredSessionsBatched);
        } else {
            pruneExpiredSessionsBatched();
        }
    }

    int pruneExpiredSessionsBatched() {
        if (db == null) return 0;
        int total = 0;
        for (int batch = 0; batch < 20; batch++) {
            int deleted = db.sql("""
                    DELETE FROM user_session
                    WHERE ctid IN (
                        SELECT ctid FROM user_session
                        WHERE (revoked = true OR expires_at < now())
                          AND expires_at < now() - make_interval(days => :days)
                        LIMIT 10000
                    )""")
                    .param("days", sessionRetentionDays)
                    .update();
            total += deleted;
            if (deleted < 10_000) break;
        }
        return total;
    }
}
