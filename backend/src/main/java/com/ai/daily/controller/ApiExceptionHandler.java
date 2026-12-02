package com.ai.daily.controller;

import com.ai.daily.dto.Result;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@Slf4j
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException error) {
        FieldError fieldError = error.getBindingResult().getFieldError();
        String message = fieldError != null && fieldError.getDefaultMessage() != null
                ? fieldError.getDefaultMessage()
                : "请求参数校验失败";
        log.debug("参数校验失败 message={}", message);
        return ResponseEntity.badRequest().body(Result.error(400, message));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Result<Void>> handleConstraintViolation(ConstraintViolationException error) {
        String message = error.getConstraintViolations().stream()
                .map(v -> v.getMessage())
                .filter(m -> m != null && !m.isBlank())
                .findFirst()
                .orElse("请求参数不合法");
        log.debug("约束校验失败 message={}", message);
        return ResponseEntity.badRequest().body(Result.error(400, message));
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseEntity<Result<Void>> handleBadRequest(Exception error) {
        log.debug("请求格式错误 detail={}", error.getMessage());
        return ResponseEntity.badRequest().body(Result.error(400, "请求格式或参数无效"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Result<Void>> handleIllegalArgument(IllegalArgumentException error) {
        String detail = error.getMessage();
        String message = detail != null && !detail.isBlank() && detail.length() <= 120
                ? detail
                : "请求参数不合法";
        log.debug("参数异常 message={}", message);
        return ResponseEntity.badRequest().body(Result.error(400, message));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Result<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException error) {
        return ResponseEntity.status(405).body(Result.error(405, "不支持的请求方法"));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Result<Void>> handleDataAccess(DataAccessException error) {
        String detail = error.getMostSpecificCause() == null
                ? String.valueOf(error.getMessage())
                : String.valueOf(error.getMostSpecificCause().getMessage());
        String message = "数据库访问失败，请稍后重试";
        if (detail.contains("Unknown column") || detail.contains("doesn't exist")) {
            message = "数据库结构与当前版本不一致，请联系管理员检查迁移状态";
        }
        log.error("数据库访问失败 detail={}", detail, error);
        return ResponseEntity.status(500).body(Result.error(500, message));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Result<Void>> handleIllegalState(IllegalStateException error) {
        String detail = error.getMessage() == null ? "" : error.getMessage();
        if ("未登录".equals(detail)) {
            return ResponseEntity.status(401).body(Result.error(401, "未登录"));
        }
        String message = "服务配置异常";
        if (detail.contains("JWT_SECRET")) {
            message = "登录密钥配置无效，请联系管理员检查配置";
        } else if (!detail.isBlank() && detail.length() <= 80) {
            message = detail;
        }
        log.error("服务状态异常 detail={}", detail, error);
        return ResponseEntity.status(500).body(Result.error(500, message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnknown(Exception error) {
        log.error("未处理异常", error);
        return ResponseEntity.status(500).body(Result.error(500, "服务暂时不可用，请稍后重试"));
    }
}
