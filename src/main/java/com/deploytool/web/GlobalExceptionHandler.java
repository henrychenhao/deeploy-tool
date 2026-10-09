package com.deploytool.web;

import com.deploytool.dto.Vos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常：统一转成 Result，前端按 ok 判断。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Vos.Result> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Vos.Result.fail(e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Vos.Result> conflict(IllegalStateException e) {
        // 典型：该服务正在部署中
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Vos.Result.fail(e.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Vos.Result> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Vos.Result.fail("文件过大，超过上传限制（500MB）"));
    }

    /** 静态资源不存在（如浏览器自动请求 favicon.ico）：静默 404，不刷日志 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Void> notFound(NoResourceFoundException e) {
        return ResponseEntity.notFound().build();
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Vos.Result> any(Exception e) {
        log.error("未处理异常", e);
        return ResponseEntity.internalServerError()
                .body(Vos.Result.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
    }
}
