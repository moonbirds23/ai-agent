package com.zzp.aiagent.api.tokenhub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.service.ReferenceImageProvider;
import com.zzp.aiagent.service.ReferenceImageProvider.ReferenceImageInput;
import com.zzp.aiagent.service.ReferenceImageProvider.ReferenceImageRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * <h3>测试目的</h3>
 * 用 mock HTTP 验证 TokenHub 参考生图适配器的请求体映射、响应纯映射、错误码分类与
 * "结果 URL 不外泄" 的冻结语义。
 *
 * <h3>测试分类</h3>
 * 单元/契约测试：RestTemplate 绑定 MockRestServiceServer，不发起真实网络请求。
 */
@DisplayName("TokenHubHyImageProvider 适配器")
class TokenHubHyImageProviderTest {

    private static final String API_KEY = "test-api-key";
    private static final String MODEL = "hy-image-v3";
    private static final String ENDPOINT =
            "https://tokenhub.example.test/v1/wand/hunyuan-image/v3-generation";
    private static final String RESULT_URL = "https://cdn.example.test/result-1.png";
    private static final String PROMPT = "一只戴帽子的猫";
    private static final String DIMENSIONS = "1024x1024";

    private RestTemplate apiTemplate;
    private RestTemplate downloadTemplate;
    private MockRestServiceServer apiServer;
    private MockRestServiceServer downloadServer;
    private TokenHubHyImageProvider provider;
    private byte[] referenceBytes;
    private byte[] resultBytes;

    @BeforeEach
    void setUp() {
        apiTemplate = new RestTemplate();
        downloadTemplate = new RestTemplate();
        apiServer = MockRestServiceServer.bindTo(apiTemplate).build();
        downloadServer = MockRestServiceServer.bindTo(downloadTemplate).build();
        provider = new TokenHubHyImageProvider(API_KEY, MODEL, ENDPOINT, "raw",
                apiTemplate, downloadTemplate, new ObjectMapper());
        referenceBytes = ReferenceImageNormalizerTest.png(64, 64);
        resultBytes = ReferenceImageNormalizerTest.png(32, 32);
    }

    @Test
    @DisplayName("请求体按 Spike 契约映射，响应结果只返回字节不泄漏临时 URL")
    void mapsRequestAndResponseWithoutLeakingResultUrl() {
        String expectedReferenceBase64 = Base64.getEncoder().encodeToString(referenceBytes);
        apiServer.expect(requestTo(ENDPOINT))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + API_KEY))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.model").value(MODEL))
                .andExpect(jsonPath("$.prompt").value(PROMPT))
                .andExpect(jsonPath("$.size").value(DIMENSIONS))
                .andExpect(jsonPath("$.revise").value(true))
                .andExpect(jsonPath("$.footnote").value("stage-g"))
                .andExpect(jsonPath("$.images.length()").value(2))
                .andExpect(jsonPath("$.images[0]").value(expectedReferenceBase64))
                .andExpect(jsonPath("$.images[1]").value(expectedReferenceBase64))
                .andRespond(withSuccess(successBody(), MediaType.APPLICATION_JSON));

        downloadServer.expect(requestTo(RESULT_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(resultBytes, MediaType.IMAGE_PNG));

        ImageGenerationResult result = provider.generate(request(2, DIMENSIONS, "stage-g"));

        assertThat(result.imageUrl()).isNull();
        assertThat(Base64.getDecoder().decode(result.imageBase64())).isEqualTo(resultBytes);
        assertThat(result.metadata())
                .containsEntry("provider", "tokenhub-" + MODEL)
                .containsEntry("model", MODEL)
                .containsEntry("size", DIMENSIONS)
                .containsEntry("mediaType", "image/png")
                .containsEntry("width", 32)
                .containsEntry("height", 32)
                .containsEntry("downloadedBytes", resultBytes.length)
                .containsEntry("providerRequestId", "req-123")
                .containsEntry("totalTokens", 20000L)
                .doesNotContainValue(RESULT_URL)
                .doesNotContainKey("url");
        assertThat(result.metadata().get("sha256")).isNotNull();

        apiServer.verify();
        downloadServer.verify();
    }

    @Test
    @DisplayName("data-uri 模式给参考图加 data URI 前缀")
    void supportsDataUriBase64Format() {
        TokenHubHyImageProvider dataUriProvider = new TokenHubHyImageProvider(API_KEY, MODEL, ENDPOINT, "data-uri",
                apiTemplate, downloadTemplate, new ObjectMapper());
        String expected = "data:image/png;base64," + Base64.getEncoder().encodeToString(referenceBytes);

        apiServer.expect(requestTo(ENDPOINT))
                .andExpect(jsonPath("$.images[0]").value(expected))
                .andRespond(withSuccess(successBody(), MediaType.APPLICATION_JSON));
        downloadServer.expect(requestTo(RESULT_URL))
                .andRespond(withSuccess(resultBytes, MediaType.IMAGE_PNG));

        ImageGenerationResult result = dataUriProvider.generate(request(1, DIMENSIONS, "stage-g"));

        assertThat(result.imageUrl()).isNull();
        apiServer.verify();
        downloadServer.verify();
    }

    @Test
    @DisplayName("footnote 为空时不发送该字段，dimensions 为空时回落默认尺寸")
    void omitsBlankFootnoteAndDefaultsSize() {
        apiServer.expect(requestTo(ENDPOINT))
                .andExpect(jsonPath("$.footnote").doesNotExist())
                .andExpect(jsonPath("$.size").value("1024x1024"))
                .andRespond(withSuccess(successBody(), MediaType.APPLICATION_JSON));
        downloadServer.expect(requestTo(RESULT_URL))
                .andRespond(withSuccess(resultBytes, MediaType.IMAGE_PNG));

        provider.generate(request(1, null, "   "));

        apiServer.verify();
        downloadServer.verify();
    }

    @ParameterizedTest(name = "HTTP {0} -> {1}")
    @DisplayName("HTTP 状态码映射到稳定业务码")
    @CsvSource({
            "401, IMAGE_PROVIDER_AUTH_FAILED",
            "403, IMAGE_PROVIDER_AUTH_FAILED",
            "429, CONCURRENCY_LIMITED",
            "402, IMAGE_PROVIDER_REJECTED",
            "422, IMAGE_PROVIDER_REJECTED",
            "451, IMAGE_PROVIDER_REJECTED",
            "500, IMAGE_PROVIDER_RESULT_UNKNOWN",
            "503, IMAGE_PROVIDER_RESULT_UNKNOWN",
            "408, IMAGE_PROVIDER_RESULT_UNKNOWN"
    })
    void mapsHttpStatusToStableErrorCode(int status, ErrorCode expected) {
        apiServer.expect(requestTo(ENDPOINT))
                .andRespond(withStatus(HttpStatus.valueOf(status))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(errorBody()));

        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g")), expected);
        apiServer.verify();
    }

    @Test
    @DisplayName("HTTP 2xx 但响应体带 error 时映射为供应商失败")
    void mapsHttp2xxWithErrorBodyToProviderFailed() {
        apiServer.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess(errorBody(), MediaType.APPLICATION_JSON));

        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g")), ErrorCode.IMAGE_PROVIDER_FAILED);
    }

    @Test
    @DisplayName("HTTP 2xx 但缺少 data[0].url 时映射为结果不确定且不重发")
    void mapsMissingResultUrlToResultUnknown() {
        apiServer.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess("{\"request_id\":\"req-1\",\"data\":[]}", MediaType.APPLICATION_JSON));

        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g")),
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);
        apiServer.verify();
    }

    @Test
    @DisplayName("结果下载失败映射为结果不确定")
    void mapsResultDownloadFailureToResultUnknown() {
        apiServer.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess(successBody(), MediaType.APPLICATION_JSON));
        downloadServer.expect(requestTo(RESULT_URL))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g")),
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);
    }

    @Test
    @DisplayName("结果不是可解码图片时映射为供应商失败")
    void rejectsNonImageResult() {
        apiServer.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess(successBody(), MediaType.APPLICATION_JSON));
        downloadServer.expect(requestTo(RESULT_URL))
                .andRespond(withSuccess("not-an-image", MediaType.IMAGE_PNG));

        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g")), ErrorCode.IMAGE_PROVIDER_FAILED);
    }

    @Test
    @DisplayName("超时与断连都映射为结果不确定，且不自动重发")
    void mapsTransportFailureToResultUnknown() {
        assertCode(() -> failingProvider(new ResourceAccessException(
                        "Read timed out", new SocketTimeoutException("Read timed out")))
                        .generate(request(1, DIMENSIONS, "stage-g")),
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);

        assertCode(() -> failingProvider(new ResourceAccessException(
                        "Connection refused", new ConnectException("Connection refused")))
                        .generate(request(1, DIMENSIONS, "stage-g")),
                ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN);
    }

    @Test
    @DisplayName("未配置 API Key 时调用前即失败，且引用数量/prompt 非法在调用前拒绝")
    void rejectsInvalidCallShapeBeforeProviderCall() {
        TokenHubHyImageProvider withoutKey = new TokenHubHyImageProvider("  ", MODEL, ENDPOINT, "raw",
                apiTemplate, downloadTemplate, new ObjectMapper());
        assertCode(() -> withoutKey.generate(request(1, DIMENSIONS, "stage-g")),
                ErrorCode.IMAGE_PROVIDER_AUTH_FAILED);

        assertCode(() -> provider.generate(request(0, DIMENSIONS, "stage-g")), ErrorCode.PARAMS_ERROR);
        assertCode(() -> provider.generate(request(4, DIMENSIONS, "stage-g")), ErrorCode.PARAMS_ERROR);
        assertCode(() -> provider.generate(request(1, DIMENSIONS, "stage-g", "   ")), ErrorCode.PARAMS_ERROR);
        assertCode(() -> provider.generate(null), ErrorCode.PARAMS_ERROR);

        apiServer.verify();
    }

    @Test
    @DisplayName("provider 名称由模型派生")
    void exposesProviderName() {
        assertThat(provider.getProviderName()).isEqualTo("tokenhub-" + MODEL);
    }

    @Test
    @DisplayName("Spring 上下文能解析 @Value 占位符并注册为唯一 ReferenceImageProvider")
    void registersAsSpringBeanWithPlaceholdersResolved() {
        new ApplicationContextRunner()
                .withBean(RestTemplateBuilder.class, () -> new RestTemplateBuilder())
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(TokenHubHyImageProvider.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ReferenceImageProvider.class);
                    assertThat(context.getBean(ReferenceImageProvider.class).getProviderName())
                            .isEqualTo("tokenhub-" + MODEL);
                });
    }

    private TokenHubHyImageProvider failingProvider(RuntimeException failure) {
        RestTemplate failing = new RestTemplate(new ClientHttpRequestFactory() {
            @Override
            public org.springframework.http.client.ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod)
                    throws IOException {
                throw failure;
            }
        });
        return new TokenHubHyImageProvider(API_KEY, MODEL, ENDPOINT, "raw", failing, failing, new ObjectMapper());
    }

    private ReferenceImageRequest request(int referenceCount, String dimensions, String footnote) {
        return request(referenceCount, dimensions, footnote, PROMPT);
    }

    private ReferenceImageRequest request(int referenceCount, String dimensions, String footnote, String prompt) {
        List<ReferenceImageInput> references = new ArrayList<>();
        for (int index = 0; index < referenceCount; index++) {
            references.add(new ReferenceImageInput((long) index + 1,
                    index == 0 ? "SUBJECT" : "STYLE", "image/png", referenceBytes, 64, 64));
        }
        return new ReferenceImageRequest(prompt, dimensions, references, footnote);
    }

    private String successBody() {
        return "{\"request_id\":\"req-123\",\"data\":[{\"url\":\"" + RESULT_URL + "\"}],"
                + "\"tokenhub_usage\":{\"total_tokens\":20000}}";
    }

    private String errorBody() {
        return "{\"error\":{\"code\":\"401009\",\"type\":\"gateway_error\",\"request_id\":\"req-err\"}}";
    }

    private static void assertCode(ThrowingCallable callable, ErrorCode expected) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(expected.getCode()));
    }
}
