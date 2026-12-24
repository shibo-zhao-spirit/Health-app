package com.healthapp.sync;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

@RestController
class SyncController {

    private static final Logger LOG = LoggerFactory.getLogger(SyncController.class);
    private final SyncService service;
    private final ObjectReader reader;

    SyncController(SyncService service, ObjectMapper json) {
        this.service = service;
        reader = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @PostMapping(value = "/api/v1/sync/batches", consumes = MediaType.APPLICATION_JSON_VALUE)
    SyncService.Result upload(@AuthenticationPrincipal Jwt jwt, @RequestBody byte[] body) {
        // 保留原始请求字节，不能对反序列化后的 JSON 重新编码再计算摘要。
        try {
            var root = reader.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
            var id = SyncBatch.idOf(root);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
            return service.upload(Long.parseLong(jwt.getSubject()), id, HexFormat.of().formatHex(digest), root);
        } catch (IOException invalidJson) {
            throw new SyncBatch.Invalid();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @ExceptionHandler(SyncBatch.Invalid.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid() {
        return Map.of("code", "INVALID_BATCH");
    }

    @ExceptionHandler(SyncService.BatchConflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() {
        return Map.of("code", "BATCH_ID_CONFLICT");
    }

    @ExceptionHandler(DataAccessException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    Map<String, String> storageFailure(DataAccessException failure) {
        // 事务已经回滚。数据库异常详情可能包含健康数据，应用日志只记录错误类型。
        LOG.error("同步批次写库失败，已回滚 ({})", failure.getClass().getSimpleName());
        return Map.of("code", "BATCH_WRITE_FAILED");
    }
}
