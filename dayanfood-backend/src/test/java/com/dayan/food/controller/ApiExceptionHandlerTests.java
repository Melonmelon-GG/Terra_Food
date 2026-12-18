package com.dayan.food.controller;

import com.dayan.food.config.RequestIdFilter;
import com.dayan.food.config.RequestTimingInterceptor;
import com.dayan.food.entity.vo.ApiErrorVO;
import com.dayan.food.mapper.AppUserMapper;
import com.dayan.food.mapper.ChallengeRedemptionMapper;
import com.dayan.food.security.AgentServiceContext;
import com.dayan.food.service.AtomicChallengeStore;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审计项 5.8：数据库约束违规映射 409，超大上传映射 413（而非 500）。
 */
class ApiExceptionHandlerTests {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void dataIntegrityConflictMapsTo409() throws NoSuchMethodException {
        ResponseStatus status = ApiExceptionHandler.class
                .getMethod("handleConflict", DataIntegrityViolationException.class, HttpServletRequest.class)
                .getAnnotation(ResponseStatus.class);

        assertEquals(HttpStatus.CONFLICT, status.value());

        HttpServletRequest request = request();
        ApiErrorVO body = handler.handleConflict(new DataIntegrityViolationException("duplicate key"), request);
        assertNotNull(body.message());
        assertEquals("test-request", body.requestId());
    }

    @Test
    void oversizedUploadMapsTo413() throws NoSuchMethodException {
        ResponseStatus status = ApiExceptionHandler.class
                .getMethod("handlePayloadTooLarge", MaxUploadSizeExceededException.class, HttpServletRequest.class)
                .getAnnotation(ResponseStatus.class);

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, status.value());

        ApiErrorVO body = handler.handlePayloadTooLarge(new MaxUploadSizeExceededException(1024L), request());
        assertNotNull(body.message());
    }

    @Test
    void responseStatusKeepsStatusAndReturnsStableErrorBody() {
        var response = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatus.CONFLICT, "同一幂等键不能用于不同内容"), request());

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("REQUEST_CONFLICT", response.getBody().code());
        assertEquals("test-request", response.getBody().requestId());
    }

    @Test
    void missingRequestHeaderMapsTo400() throws Exception {
        var method = AgentInternalController.class.getDeclaredMethod("recommendations",
                String.class, String.class, String.class, String.class, String.class, boolean.class, int.class);
        var param = new MethodParameter(method, 0);
        var body = handler.handleMalformedRequest(new MissingRequestHeaderException("X-MCP-Backend-Token", param), request());
        assertEquals("MALFORMED_REQUEST", body.code());
        assertEquals("test-request", body.requestId());
    }

    @Test
    void requestTimingInterceptorPreservesFilterRequestIdHeaderAndBodyMatch() throws Exception {
        var filter = new RequestIdFilter();
        var interceptor = new RequestTimingInterceptor();
        var req = new MockHttpServletRequest("GET", "/api/foods/catalog");
        var res = new MockHttpServletResponse();

        filter.doFilter(req, res, (request, response) -> interceptor.preHandle(
                (HttpServletRequest) request, (HttpServletResponse) response, new Object()));

        String headerId = res.getHeader("X-Request-ID");
        assertNotNull(headerId);
        var error = handler.handleResponseStatus(new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad"), req);
        assertEquals(headerId, error.getBody().requestId());
    }

    @Test
    void challengeStoreRedisFailureMapsTo503AndAgentContextPreserves503() {
        var redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenThrow(new DataAccessResourceFailureException("redis down"));
        var store = new AtomicChallengeStore(redis, mock(ChallengeRedemptionMapper.class));
        var redisEx = assertThrows(ResponseStatusException.class,
                () -> store.issue("REGISTER", "user@example.com", "1234", Duration.ofMinutes(5)));
        assertEquals(503, redisEx.getStatusCode().value());

        var ctx = new AgentServiceContext("short", mock(AppUserMapper.class));
        var ctxEx = assertThrows(ResponseStatusException.class, () -> ctx.verify("YTE.b", "subj"));
        assertEquals(503, ctxEx.getStatusCode().value());
    }

    private HttpServletRequest request() {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getAttribute(RequestIdFilter.ATTRIBUTE)).thenReturn("test-request");
        return request;
    }
}
