package org.scholarflow.web.application;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.scholarflow.auth.api.SessionGrant;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在线写入由调用方提供当前权限检查、加锁读版本及首次办理逻辑。 */
@Service
public class WriteReceipts {
    public sealed interface Principal permits Account, Guest {}

    public record Account(UUID accountId) implements Principal {
        public Account {
            Objects.requireNonNull(accountId);
        }
    }

    /** 由认证模块提供的匿名上下文内部编号，不接受客户端的 Cookie 或防伪值。 */
    public record Guest(UUID contextId) implements Principal {
        public Guest {
            Objects.requireNonNull(contextId);
        }
    }

    /** operation 使用 OpenAPI operationId，path 使用服务端解析后的实际资源路径。 */
    public record Request(
            UUID requestId,
            UUID key,
            String operation,
            String method,
            String path,
            Long expectedVersion) {
        public Request {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(key);
            if (!operation.matches("[a-zA-Z][a-zA-Z0-9]*")
                    || !method.matches("POST|PUT|PATCH")
                    || !path.startsWith("/api/v1/")
                    || (expectedVersion != null && expectedVersion < 0)) {
                throw new IllegalArgumentException("Invalid write request");
            }
        }
    }

    /** result_ref 是服务端生成的受限文本引用，例如 UUID 或 local/receipt。不能传入请求正文或凭据。 */
    public record Result(int status, String reference) {
        public Result(int status, UUID id) {
            this(status, id.toString());
        }

        public Result {
            if (reference == null || reference.isBlank())
                throw new IllegalArgumentException("Missing result reference");
            if (status < 200 || status > 202)
                throw new IllegalArgumentException("Invalid result status");
        }
    }

    public record Outcome(UUID requestId, Result result, boolean replayed) {}

    public static class Conflict extends RuntimeException {
        public Conflict(String message) {
            super(message);
        }
    }

    private final ReceiptStore receipts;
    private final RequestFingerprint fingerprints;

    public WriteReceipts(ReceiptStore receipts, RequestFingerprint fingerprints) {
        this.receipts = receipts;
        this.fingerprints = fingerprints;
    }

    /** 附件摘要在进入事务前计算，仅首次办理时加锁读取版本。 新事务使用 READ COMMITTED。加入外层事务时沿用其隔离级别，旧快照冲突须回滚后用原键重试。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Outcome execute(
            Request request,
            RequestFingerprint.Content content,
            Supplier<Principal> authorize,
            LongSupplier lockAndReadVersion,
            Function<String, Result> perform) {
        Principal verified = Objects.requireNonNull(authorize.get());
        String principal = fingerprints.principal(verified);
        var stored = begin(principal, request, content);
        if (stored.isPresent()) {
            if (request.operation().equals("register")
                    || request.path().equals("/api/v1/registrations")) throw registrationConflict();
            return new Outcome(request.requestId(), stored.get(), true);
        }
        if (request.expectedVersion() != null
                && request.expectedVersion() != readVersion(lockAndReadVersion))
            throw new Conflict("对象版本已变化，请重新读取后提交");
        Result result = Objects.requireNonNull(perform.apply(businessKey(principal, request)));
        receipts.finish(principal, request, result);
        return new Outcome(request.requestId(), result, false);
    }

    /** 首次注册只把账号编号保存为回执，原始会话凭据仅在事务成功后交给 HTTP 层。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SessionGrant register(
            UUID requestId,
            UUID key,
            Principal actor,
            RequestFingerprint.Content content,
            Supplier<SessionGrant> create) {
        var request =
                new Request(requestId, key, "register", "POST", "/api/v1/registrations", null);
        String principal = fingerprints.principal(actor);
        if (begin(principal, request, content).isPresent()) throw registrationConflict();
        SessionGrant grant = create.get();
        receipts.finish(principal, request, new Result(201, grant.account().id()));
        return grant;
    }

    private static Conflict registrationConflict() {
        return new Conflict("注册已完成，请检查当前会话或使用原账号登录");
    }

    private static String businessKey(String principal, Request request) {
        return principal + ":" + request.operation() + ":" + request.key();
    }

    private Optional<Result> begin(
            String principal, Request request, RequestFingerprint.Content content) {
        String digest = fingerprints.digest(request, content);
        if (!receipts.tryLock(businessKey(principal, request))) throw new Conflict("请求正在办理，请稍后查询");
        var stored = completed(principal, request, digest);
        if (stored.isPresent()) return stored;
        receipts.begin(principal, request, digest);
        return Optional.empty();
    }

    /** 改密成功后原密码已失效。先查已提交的回执，未命中时仍由 execute 加锁复核。 */
    Optional<Result> completed(Account actor, Request request, RequestFingerprint.Content content) {
        return completed(
                fingerprints.principal(actor), request, fingerprints.digest(request, content));
    }

    private Optional<Result> completed(String principal, Request request, String digest) {
        return receipts.find(principal, request)
                .map(
                        entry -> {
                            if (!entry.digest().equals(digest)) throw new Conflict("同一请求键对应的内容不一致");
                            return entry.result();
                        });
    }

    private static long readVersion(LongSupplier lockAndReadVersion) {
        try {
            return lockAndReadVersion.getAsLong();
        } catch (DataAccessException failure) {
            // 外层可重复读快照已过期时，PostgreSQL 在锁行阶段拒绝继续。让事务整体回滚。
            if (failure.getMostSpecificCause() instanceof SQLException sql
                    && "40001".equals(sql.getSQLState())) {
                throw new Conflict("对象版本已变化，请重新读取后提交");
            }
            throw failure;
        }
    }
}
