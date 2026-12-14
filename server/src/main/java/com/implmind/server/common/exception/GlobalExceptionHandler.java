package com.implmind.server.common.exception;

import com.implmind.server.common.response.ApiResponse;
import jakarta.validation.ConstraintViolationException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.lang.Nullable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * 把所有异常转成统一响应 {@code {code, message, data, traceId}}。
 *
 * <p>继承 {@link ResponseEntityExceptionHandler}，让框架层异常（404、405、请求体不可读等）也走同一个出口。 框架层错误码的规则见 {@link
 * #codeFor(int)}，与 ARCHITECTURE.md 5.2 一致。
 *
 * <p>响应里只放对调用方有用的信息：校验错误只给字段名和提示，不回显用户提交的值；未预期异常不返回异常消息，详情只写日志（带 traceId）。
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(BusinessException.class)
  public ResponseEntity<Object> handleBusiness(BusinessException ex) {
    ErrorCode code = ex.errorCode();
    return respond(code.httpStatus(), ApiResponse.error(code, ex.getMessage()), null);
  }

  /** {@code @Validated} 加在类上、校验方法参数（如 {@code @RequestParam}）时抛出。 */
  @ExceptionHandler(ConstraintViolationException.class)
  public ResponseEntity<Object> handleConstraintViolation(ConstraintViolationException ex) {
    String detail =
        ex.getConstraintViolations().stream()
            .map(v -> lastSegment(v.getPropertyPath().toString()) + ": " + v.getMessage())
            .sorted()
            .collect(Collectors.joining("; "));
    return respond(
        400, ApiResponse.error(ErrorCode.VALIDATION_FAILED, validationMessage(detail)), null);
  }

  /**
   * 方法级权限（{@code @PreAuthorize}）拒绝时抛出。不处理的话会落进下面的"未预期异常"变成 500。 过滤器链里的 401、403 另由 JsonAuthHandlers
   * 处理。
   */
  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<Object> handleAccessDenied(AccessDeniedException ex) {
    return respond(
        403, ApiResponse.error(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.message()), null);
  }

  @ExceptionHandler(AuthenticationException.class)
  public ResponseEntity<Object> handleAuthentication(AuthenticationException ex) {
    return respond(
        401, ApiResponse.error(ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.message()), null);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Object> handleUnexpected(Exception ex) {
    log.error("未处理的异常", ex);
    return respond(
        500, ApiResponse.error(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.message()), null);
  }

  @Override
  protected ResponseEntity<Object> handleMethodArgumentNotValid(
      MethodArgumentNotValidException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String detail =
        ex.getBindingResult().getAllErrors().stream()
            .map(GlobalExceptionHandler::describe)
            .sorted()
            .collect(Collectors.joining("; "));
    return respond(
        400, ApiResponse.error(ErrorCode.VALIDATION_FAILED, validationMessage(detail)), headers);
  }

  @Override
  protected ResponseEntity<Object> handleHandlerMethodValidationException(
      HandlerMethodValidationException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    String detail =
        ex.getAllErrors().stream()
            .map(MessageSourceResolvable::getDefaultMessage)
            .sorted()
            .collect(Collectors.joining("; "));
    return respond(
        400, ApiResponse.error(ErrorCode.VALIDATION_FAILED, validationMessage(detail)), headers);
  }

  @Override
  protected ResponseEntity<Object> handleHttpMessageNotReadable(
      HttpMessageNotReadableException ex,
      HttpHeaders headers,
      HttpStatusCode status,
      WebRequest request) {
    return respond(400, ApiResponse.error(ErrorCode.VALIDATION_FAILED, "请求体格式错误"), headers);
  }

  /** 其余框架层异常（404、405、415、类型转换失败等）的统一出口。 */
  @Override
  protected ResponseEntity<Object> handleExceptionInternal(
      Exception ex,
      @Nullable Object body,
      HttpHeaders headers,
      HttpStatusCode statusCode,
      WebRequest request) {
    int status = statusCode.value();
    if (statusCode.is5xxServerError()) {
      log.error("框架层服务端错误", ex);
    }
    return respond(status, ApiResponse.error(codeFor(status), messageFor(status)), headers);
  }

  private static ResponseEntity<Object> respond(
      int httpStatus, ApiResponse<Void> body, @Nullable HttpHeaders headers) {
    ResponseEntity.BodyBuilder builder = ResponseEntity.status(httpStatus);
    if (headers != null) {
      builder.headers(headers);
    }
    // 显式指定 JSON：即使客户端 Accept 为 text/html，错误响应也保持统一格式
    return builder.contentType(MediaType.APPLICATION_JSON).body(body);
  }

  /**
   * 框架层错误的错误码。400 固定为 40001；415 是独立的 41501（41500 只给上传文件的类型校验）；其余按 “HTTP 状态码 × 100”，与
   * ARCHITECTURE.md 5.2 一致。
   */
  private static int codeFor(int httpStatus) {
    return switch (httpStatus) {
      case 400 -> ErrorCode.VALIDATION_FAILED.code();
      case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE.code();
      default -> httpStatus * 100;
    };
  }

  private static String messageFor(int httpStatus) {
    return switch (httpStatus) {
      case 400 -> ErrorCode.VALIDATION_FAILED.message();
      case 404 -> ErrorCode.NOT_FOUND.message();
      case 405 -> ErrorCode.METHOD_NOT_ALLOWED.message();
      case 406 -> ErrorCode.NOT_ACCEPTABLE.message();
      case 413 -> ErrorCode.FILE_TOO_LARGE.message();
      case 415 -> ErrorCode.UNSUPPORTED_MEDIA_TYPE.message();
      case 500 -> ErrorCode.INTERNAL_ERROR.message();
      default -> httpStatus >= 500 ? "服务暂时不可用" : "请求失败";
    };
  }

  private static String validationMessage(String detail) {
    return detail.isBlank()
        ? ErrorCode.VALIDATION_FAILED.message()
        : ErrorCode.VALIDATION_FAILED.message() + ": " + detail;
  }

  /** 只取字段名和提示，不带被拒绝的值（可能是密码等敏感内容）。 */
  private static String describe(ObjectError error) {
    return error instanceof FieldError fe
        ? fe.getField() + ": " + fe.getDefaultMessage()
        : error.getDefaultMessage();
  }

  /** {@code create.arg0.name} → {@code name}。 */
  private static String lastSegment(String path) {
    int dot = path.lastIndexOf('.');
    return dot < 0 ? path : path.substring(dot + 1);
  }
}
