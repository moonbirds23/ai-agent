package com.zzp.aiagent.api.tokenhub;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.image.ImageGenerationResult;
import com.zzp.aiagent.service.ReferenceImageProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * TokenHub {@code hy-image-v3} 参考生图 provider（Stage G4.2）。
 *
 * <p>调用形态对照 G0 Spike（{@code scripts/stage-g-spike/.../StageGProviderSpike.java}）：
 * 同步 REST + Bearer，请求体 {@code {model, prompt, size, footnote, revise, images[]}}，
 * {@code images[]} 为参考图 Base64（{@code raw} 或 {@code data-uri}），响应取
 * {@code data[0].url} / {@code request_id} / {@code tokenhub_usage.total_tokens}。
 *
 * <p>与 Spike 的差异：
 * <ul>
 *   <li>Spike 用 JDK {@code HttpClient} 的单一 overall timeout；生产用 RestTemplate，
 *       connect 10s + read {@code tokenhub.hy.image.timeout.seconds}（默认 180s）对齐 overall 预算；</li>
 *   <li>Spike 把结果文件落盘做证据；生产在 provider 内部即时下载结果字节并只返回 Base64，
 *       供应商临时 URL（12 小时有效）不落库、不进 API、不进 metadata；</li>
 *   <li>Spike 在证据里记录 {@code usageTokens}；生产把它放进 {@code ImageGenerationResult.metadata}。</li>
 * </ul>
 *
 * <p>错误码映射（G0/G4 冻结）：
 * <ul>
 *   <li>401/403 -&gt; {@link ErrorCode#IMAGE_PROVIDER_AUTH_FAILED}</li>
 *   <li>429 -&gt; {@link ErrorCode#CONCURRENCY_LIMITED}</li>
 *   <li>402/422/451（及其它非重试 4xx）-&gt; {@link ErrorCode#IMAGE_PROVIDER_REJECTED}</li>
 *   <li>5xx / 超时 / 断连 -&gt; {@link ErrorCode#IMAGE_PROVIDER_RESULT_UNKNOWN}，<b>不自动重发</b></li>
 * </ul>
 */
@Service
@Slf4j
public class TokenHubHyImageProvider implements ReferenceImageProvider {

    static final String DEFAULT_MODEL = "hy-image-v3";
    static final String DEFAULT_ENDPOINT =
            "https://tokenhub.tencentmaas.com/v1/wand/hunyuan-image/v3-generation";
    static final String DEFAULT_BASE64_FORMAT = "raw";
    static final String BASE64_FORMAT_DATA_URI = "data-uri";
    static final int DEFAULT_TIMEOUT_SECONDS = 180;
    static final int DEFAULT_DOWNLOAD_TIMEOUT_SECONDS = 30;
    static final int CONNECT_TIMEOUT_SECONDS = 10;
    /** G0 冻结：footnote 最多 16 字符。 */
    static final int FOOTNOTE_MAX_LENGTH = 16;
    static final String DEFAULT_SIZE = "1024x1024";

    private final String apiKey;
    private final String model;
    private final String endpoint;
    private final String base64Format;
    private final RestTemplate apiRestTemplate;
    private final RestTemplate downloadRestTemplate;
    private final ObjectMapper mapper;

    @Autowired
    public TokenHubHyImageProvider(
            @Value("${tokenhub.api.key:}") String apiKey,
            @Value("${tokenhub.hy.image.model:" + DEFAULT_MODEL + "}") String model,
            @Value("${tokenhub.hy.image.endpoint:" + DEFAULT_ENDPOINT + "}") String endpoint,
            @Value("${tokenhub.image.base64.format:" + DEFAULT_BASE64_FORMAT + "}") String base64Format,
            @Value("${tokenhub.hy.image.timeout.seconds:${REFERENCE_IMAGE_TIMEOUT_SECONDS:"
                    + DEFAULT_TIMEOUT_SECONDS + "}}") int timeoutSeconds,
            @Value("${tokenhub.hy.image.download.timeout.seconds:"
                    + DEFAULT_DOWNLOAD_TIMEOUT_SECONDS + "}") int downloadTimeoutSeconds,
            RestTemplateBuilder restTemplateBuilder,
            ObjectMapper mapper) {
        this(apiKey, model, endpoint, base64Format,
                buildRestTemplate(restTemplateBuilder, timeoutSeconds),
                buildRestTemplate(restTemplateBuilder, downloadTimeoutSeconds),
                mapper);
    }

    /** 供单测注入 mock HTTP 客户端的构造器（同包可见）。 */
    TokenHubHyImageProvider(String apiKey,
                            String model,
                            String endpoint,
                            String base64Format,
                            RestTemplate apiRestTemplate,
                            RestTemplate downloadRestTemplate,
                            ObjectMapper mapper) {
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? DEFAULT_MODEL : model.trim();
        this.endpoint = endpoint == null || endpoint.isBlank() ? DEFAULT_ENDPOINT : endpoint.trim();
        this.base64Format = normalizeBase64Format(base64Format);
        this.apiRestTemplate = apiRestTemplate;
        this.downloadRestTemplate = downloadRestTemplate;
        this.mapper = mapper;
    }

    private static RestTemplate buildRestTemplate(RestTemplateBuilder builder, int readTimeoutSeconds) {
        return builder
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .readTimeout(Duration.ofSeconds(readTimeoutSeconds))
                .build();
    }

    private static String normalizeBase64Format(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_BASE64_FORMAT;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!DEFAULT_BASE64_FORMAT.equals(normalized) && !BASE64_FORMAT_DATA_URI.equals(normalized)) {
            throw new IllegalStateException("TOKENHUB_IMAGE_BASE64_FORMAT 必须是 raw 或 data-uri");
        }
        return normalized;
    }

    @Override
    public ImageGenerationResult generate(ReferenceImageRequest request) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_AUTH_FAILED, "TokenHub API Key 未配置");
        }
        if (request == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考生图请求不能为空");
        }
        List<ReferenceImageInput> references = request.references();
        if (references.isEmpty() || references.size() > ReferenceImageNormalizer.MAX_REFERENCES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "参考图数量必须为 1~" + ReferenceImageNormalizer.MAX_REFERENCES + " 张");
        }
        String prompt = request.prompt();
        if (prompt == null || prompt.isBlank()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考生图 prompt 不能为空");
        }
        String size = request.dimensions() == null || request.dimensions().isBlank()
                ? DEFAULT_SIZE
                : request.dimensions().trim();

        String payload = buildRequestBody(prompt, size, references, request.footnote());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        log.info("[TokenHubHyImage] 开始参考生图 referenceCount={} size={} promptLength={}",
                references.size(), size, prompt.length());

        String responseBody = postGeneration(payload, headers);

        // 供应商已受理（HTTP 2xx）：以下任何失败都不得自动重发。
        JsonNode root = parseJson(responseBody);
        if (root == null) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                    "TokenHub 响应无法解析，生成结果不确定");
        }
        if (root.hasNonNull("error")) {
            String summary = summarizeProviderError(root.path("error"));
            log.warn("[TokenHubHyImage] 供应商返回业务错误 {}", summary);
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 拒绝了本次参考生图请求");
        }

        JsonNode first = root.path("data");
        JsonNode item = first.isArray() && first.size() > 0 ? first.get(0) : null;
        String resultUrl = item == null ? "" : item.path("url").asText("");
        if (resultUrl.isBlank()) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                    "TokenHub 响应缺少结果地址，生成结果不确定");
        }

        DownloadedImage downloaded = downloadResult(resultUrl);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("provider", getProviderName());
        metadata.put("model", model);
        metadata.put("size", size);
        metadata.put("mediaType", downloaded.mediaType());
        metadata.put("width", downloaded.width());
        metadata.put("height", downloaded.height());
        metadata.put("downloadedBytes", downloaded.bytes().length);
        metadata.put("sha256", sha256(downloaded.bytes()));
        String providerRequestId = root.path("request_id").asText("");
        if (!providerRequestId.isBlank()) {
            metadata.put("providerRequestId", providerRequestId);
        }
        long totalTokens = root.path("tokenhub_usage").path("total_tokens").asLong(-1);
        if (totalTokens >= 0) {
            metadata.put("totalTokens", totalTokens);
        }

        log.info("[TokenHubHyImage] 参考生图成功 referenceCount={} bytes={} width={} height={}",
                references.size(), downloaded.bytes().length, downloaded.width(), downloaded.height());

        // 结果 URL 只用于上面的即时下载，绝不进入返回值。
        return new ImageGenerationResult(
                null,
                Base64.getEncoder().encodeToString(downloaded.bytes()),
                item.path("revised_prompt").asText(null),
                Map.copyOf(metadata));
    }

    private String postGeneration(String payload, HttpHeaders headers) {
        try {
            ResponseEntity<String> response = apiRestTemplate.exchange(
                    endpoint, HttpMethod.POST, new HttpEntity<>(payload, headers), String.class);
            return response.getBody();
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            log.warn("[TokenHubHyImage] 生成调用失败 httpStatus={} errorSummary={}",
                    status, summarizeProviderError(e.getResponseBodyAsString()));
            throw mapHttpStatus(status);
        } catch (ResourceAccessException e) {
            log.warn("[TokenHubHyImage] 生成调用传输失败 timeout={}", isTimeout(e));
            throw mapTransportFailure(e);
        } catch (RestClientException e) {
            log.warn("[TokenHubHyImage] 生成调用异常 {}", e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 调用失败");
        }
    }

    private DownloadedImage downloadResult(String resultUrl) {
        byte[] bytes;
        String responseMediaType;
        try {
            ResponseEntity<byte[]> response = downloadRestTemplate.exchange(
                    URI.create(resultUrl), HttpMethod.GET, HttpEntity.EMPTY, byte[].class);
            bytes = response.getBody();
            MediaType contentType = response.getHeaders().getContentType();
            responseMediaType = contentType == null ? null : contentType.toString();
        } catch (HttpStatusCodeException e) {
            log.warn("[TokenHubHyImage] 结果下载失败 httpStatus={}", e.getStatusCode().value());
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN, "TokenHub 结果下载失败");
        } catch (RestClientException | IllegalArgumentException e) {
            log.warn("[TokenHubHyImage] 结果下载异常 {}", e.getClass().getSimpleName());
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN, "TokenHub 结果下载失败");
        }

        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 返回空图片");
        }
        String mediaType = ReferenceImageNormalizer.detectMediaType(bytes);
        if (mediaType == null && responseMediaType != null && responseMediaType.startsWith("image/")) {
            mediaType = responseMediaType;
        }
        if (mediaType == null || !mediaType.startsWith("image/")) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 返回的图片格式不受支持");
        }
        ReferenceImageNormalizer.ImageProbe probe;
        try {
            probe = ReferenceImageNormalizer.probe(bytes);
        } catch (BusinessException e) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 返回的图片无法解码");
        }
        return new DownloadedImage(bytes, probe.mediaType(), probe.width(), probe.height());
    }

    String buildRequestBody(String prompt, String size,
                            List<ReferenceImageInput> references, String footnote) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("prompt", prompt);
        body.put("size", size);
        if (footnote != null && !footnote.isBlank()) {
            body.put("footnote", truncate(footnote.trim(), FOOTNOTE_MAX_LENGTH));
        }
        body.put("revise", true);
        ArrayNode images = body.putArray("images");
        for (ReferenceImageInput reference : references) {
            images.add(encodeReference(reference));
        }
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "参考生图请求体构造失败");
        }
    }

    private String encodeReference(ReferenceImageInput reference) {
        if (reference == null || reference.bytes() == null || reference.bytes().length == 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图内容为空");
        }
        if (BASE64_FORMAT_DATA_URI.equals(base64Format)) {
            return ReferenceImageNormalizer.toDataUri(reference.mediaType(), reference.bytes());
        }
        return ReferenceImageNormalizer.encodeBase64(reference.bytes());
    }

    private JsonNode parseJson(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(body);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /** 只保留供应商错误码/类型/请求 ID，绝不把供应商响应原文写进异常或日志正文。 */
    private String summarizeProviderError(JsonNode error) {
        if (error == null || error.isMissingNode()) {
            return "unparseable_provider_error";
        }
        String code = error.path("code").asText("UNKNOWN");
        String type = error.path("type").asText("provider_error");
        String requestId = error.path("request_id").asText("");
        return "code=" + code + ",type=" + type + (requestId.isBlank() ? "" : ",requestId=" + requestId);
    }

    private String summarizeProviderError(String body) {
        JsonNode root = parseJson(body);
        return summarizeProviderError(root == null ? null : root.path("error"));
    }

    /**
     * HTTP 状态码到稳定业务码的纯映射。
     * 5xx 与超时语义冻结为 {@code RESULT_UNKNOWN}，调用方不得据此自动重发。
     */
    static BusinessException mapHttpStatus(int status) {
        if (status == 401 || status == 403) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_AUTH_FAILED, "TokenHub 鉴权失败");
        }
        if (status == 429) {
            return new BusinessException(ErrorCode.CONCURRENCY_LIMITED, "TokenHub 并发或速率受限");
        }
        if (status == 402 || status == 422 || status == 451) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_REJECTED, "TokenHub 拒绝本次参考生图请求");
        }
        if (status >= 500) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                    "TokenHub 服务异常，生成结果不确定");
        }
        if (status == 408) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                    "TokenHub 请求超时，生成结果不确定");
        }
        if (status >= 400) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_REJECTED, "TokenHub 拒绝本次参考生图请求");
        }
        return new BusinessException(ErrorCode.IMAGE_PROVIDER_FAILED, "TokenHub 调用失败");
    }

    /** 超时/断连一律映射为 {@code RESULT_UNKNOWN}：无法证明供应商是否已受理或计费。 */
    static BusinessException mapTransportFailure(Exception failure) {
        if (isTimeout(failure)) {
            return new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                    "TokenHub 请求超时，生成结果不确定");
        }
        return new BusinessException(ErrorCode.IMAGE_PROVIDER_RESULT_UNKNOWN,
                "TokenHub 连接中断，生成结果不确定");
    }

    private static boolean isTimeout(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            String name = current.getClass().getSimpleName().toLowerCase(Locale.ROOT);
            if (name.contains("timeout") || name.contains("timedout")) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @Override
    public String getProviderName() {
        return "tokenhub-" + model;
    }

    private record DownloadedImage(byte[] bytes, String mediaType, int width, int height) {
    }
}
