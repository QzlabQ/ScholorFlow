package org.scholarflow.web.http;

import static org.scholarflow.common.api.ApplicationError.Code.*;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.scholarflow.auth.api.LoginNameTakenException;
import org.scholarflow.auth.api.UnauthenticatedException;
import org.scholarflow.common.api.AuditWriteException;
import org.scholarflow.common.api.RequestContext;
import org.scholarflow.portal.api.Claims;
import org.scholarflow.portal.api.PortalManagement;
import org.scholarflow.portal.api.PortalReads;
import org.scholarflow.web.infrastructure.AuditFailures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@RestControllerAdvice
final class ApiAdvice implements ResponseBodyAdvice<Object> {
    private static final Logger LOG = LoggerFactory.getLogger(ApiAdvice.class);
    private final ObjectMapper mapper;

    ApiAdvice(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public boolean supports(
            MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(
            Object body,
            MethodParameter method,
            MediaType type,
            Class<? extends HttpMessageConverter<?>> converter,
            ServerHttpRequest request,
            ServerHttpResponse response) {
        if (body == null
                || !MediaType.APPLICATION_JSON.isCompatibleWith(type)
                || !(request instanceof ServletServerHttpRequest servlet)) return body;
        var context = context(servlet.getServletRequest());
        if (context == null || response.getHeaders().containsHeader("Content-Disposition"))
            return body;
        if (mapper.valueToTree(body) instanceof ObjectNode json) {
            json.put("request_id", context.requestId().toString());
            json.put("schema_version", context.schemaVersion());
            return json;
        }
        return body;
    }

    private static RequestContext context(HttpServletRequest request) {
        return (RequestContext) request.getAttribute(RequestContext.class.getName());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> handle(Exception error, HttpServletRequest request)
            throws Exception {
        var context = context(request);
        if (context == null) throw error;
        var failure =
                switch (error) {
                    case ApiFailure expected -> expected;
                    case Claims.Failure claim -> new ApiFailure(claim.code(), claim.getMessage());
                    case PortalReads.Incomplete ignored ->
                            new ApiFailure(SERVICE_UNAVAILABLE, "公开资料缺少可展示的出处");
                    case PortalManagement.Missing ignored -> new ApiFailure(NOT_FOUND, "门户不存在");
                    case PortalManagement.Forbidden ignored ->
                            new ApiFailure(FORBIDDEN, "仅门户管理者可操作");
                    case PortalManagement.Ineligible ignored ->
                            new ApiFailure(FORBIDDEN, "成果不属于本人已核实的正式公开成果");
                    case LoginNameTakenException ignored -> new ApiFailure(CONFLICT, "登录名已被使用");
                    case UnauthenticatedException ignored ->
                            new ApiFailure(UNAUTHENTICATED, "需要登录或登录信息无效");
                    case AuditWriteException ignored -> auditWriteFailed();
                    case DataIntegrityViolationException failureOfWrite
                            when AuditFailures.isAuditWrite(failureOfWrite) ->
                            auditWriteFailed();
                    case MaxUploadSizeExceededException ignored ->
                            new ApiFailure(PAYLOAD_TOO_LARGE, "上传内容过大");
                    case HttpMediaTypeNotSupportedException ignored ->
                            new ApiFailure(UNSUPPORTED_MEDIA_TYPE, "请求正文类型无效");
                    case NoResourceFoundException ignored -> new ApiFailure(NOT_FOUND, "资源不存在或不可见");
                    case DataAccessResourceFailureException ignored -> databaseUnavailable();
                    case CannotCreateTransactionException ignored -> databaseUnavailable();
                    case QueryTimeoutException ignored -> databaseUnavailable();
                    case org.scholarflow.web.application.WriteReceipts.Conflict conflict ->
                            new ApiFailure(CONFLICT, conflict.getMessage());
                    case org.scholarflow.web.application.CorrectionService.NotFound ignored ->
                            new ApiFailure(NOT_FOUND, "纠错记录不存在或不可见");
                    case org.scholarflow.processing.api.RevisionValues.Invalid ignored ->
                            new ApiFailure(INVALID_INPUT, "请核对修订属性、取值及目标类型");
                    case org.scholarflow.processing.api.WorkReviews.Missing ignored ->
                            new ApiFailure(NOT_FOUND, "成果不存在");
                    case org.scholarflow.processing.api.WorkReviews.Conflict ignored ->
                            new ApiFailure(CONFLICT, "成果版本或审核条件已变化，请重新核对");
                    case org.scholarflow.processing.api.MatchDecisions.Missing ignored ->
                            new ApiFailure(NOT_FOUND, "候选或合并记录不存在");
                    case org.scholarflow.processing.api.MatchDecisions.Conflict conflict ->
                            new ApiFailure(CONFLICT, conflict.getMessage());
                    case org.scholarflow.processing.api.MatchDecisions.InvalidInput invalid ->
                            new ApiFailure(INVALID_INPUT, invalid.getMessage());
                    case org.scholarflow.web.application.ReviewDecisions.EvidenceUnavailable
                                    ignored ->
                            new ApiFailure(SERVICE_UNAVAILABLE, "无法保存审核依据，请稍后重试");
                    case org.scholarflow.web.application.CandidateDecisions.EvidenceUnavailable
                                    ignored ->
                            new ApiFailure(SERVICE_UNAVAILABLE, "无法读写合并证据，请稍后重试");
                    case org.scholarflow.web.application.ClaimWrites.ProofUnavailable ignored ->
                            new ApiFailure(SERVICE_UNAVAILABLE, "无法保存或读取认领证明，请稍后重试");
                    case RestClientException ignored ->
                            new ApiFailure(
                                    SERVICE_UNAVAILABLE,
                                    request.getRequestURI().matches("/api/v1/(search|suggestions)")
                                            ? "检索服务暂不可用"
                                            : "依赖服务暂不可用");
                    default -> {
                        if (error instanceof HttpMessageNotReadableException
                                || error instanceof BindException
                                || error instanceof MethodArgumentTypeMismatchException
                                || error instanceof ServletRequestBindingException
                                || error instanceof HttpRequestMethodNotSupportedException
                                || error instanceof MissingServletRequestPartException
                                || error instanceof MultipartException
                                || (error instanceof HandlerMethodValidationException validation
                                        && !validation.isForReturnValue())) {
                            yield new ApiFailure(INVALID_INPUT, "请求参数或正文无效");
                        }
                        LOG.error(
                                "API request failed request_id={} type={}",
                                context.requestId(),
                                error.getClass().getSimpleName());
                        yield new ApiFailure(INTERNAL_ERROR, "处理失败，请凭请求编号查询");
                    }
                };
        return failure.response(context);
    }

    private static ApiFailure auditWriteFailed() {
        return new ApiFailure(AUDIT_WRITE_FAILED, "操作记录保存失败，本次变更已取消。");
    }

    static ApiFailure databaseUnavailable() {
        return new ApiFailure(SERVICE_UNAVAILABLE, "数据库暂不可用，无法核实当前资料");
    }
}
