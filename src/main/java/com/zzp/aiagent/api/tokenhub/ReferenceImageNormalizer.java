package com.zzp.aiagent.api.tokenhub;

import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.model.dto.chat.ReferenceBinding;
import com.zzp.aiagent.service.ReferenceImageProvider;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * 参考图归一化层（Stage G4.3）：纯处理、无状态、不发网络请求，可在调用供应商之前独立单测。
 *
 * <p>G0 冻结规则（见 {@code docs/stage-g0-validation.md}）：
 * <ul>
 *   <li>数量 1~3 张；</li>
 *   <li>单张不超过 10MB；</li>
 *   <li>格式白名单 PNG / JPEG / JPG（按魔数判定，不信任文件名或声明类型）；</li>
 *   <li>边长 512~2048，面积不超过 1024x1024。</li>
 * </ul>
 *
 * <p>非法输入在调用供应商之前被拒绝，并给出稳定业务码，绝不产生供应商调用。
 */
public final class ReferenceImageNormalizer {

    /** 参考图数量上限，与 {@link ReferenceBinding#MAX_REFERENCES} 保持一致。 */
    public static final int MAX_REFERENCES = ReferenceBinding.MAX_REFERENCES;
    /** 单张参考图字节上限：10MB。 */
    public static final long MAX_BYTES_PER_IMAGE = 10L * 1024 * 1024;
    /** 边长下限：512。 */
    public static final int MIN_EDGE = 512;
    /** 边长上限：2048。 */
    public static final int MAX_EDGE = 2048;
    /** 面积上限：1024x1024。 */
    public static final long MAX_AREA = 1024L * 1024;

    public static final String MEDIA_TYPE_PNG = "image/png";
    public static final String MEDIA_TYPE_JPEG = "image/jpeg";

    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

    private ReferenceImageNormalizer() {
    }

    /**
     * 归一化输入：供应商调用前的参考图原始字节。
     *
     * @param pictureId 参考图 ID
     * @param role      SUBJECT/STYLE/COLOR/COMPOSITION，可空（空则按位置取默认角色）
     * @param bytes     原始图片字节
     */
    public record RawReferenceImage(Long pictureId, String role, byte[] bytes) {
    }

    /**
     * 图片探测结果：由魔数 + 图片头解析得到，不解码完整像素。
     *
     * @param mediaType image/png 或 image/jpeg
     * @param width     像素宽
     * @param height    像素高
     */
    public record ImageProbe(String mediaType, int width, int height) {
    }

    /**
     * 把最多 3 张参考图归一化为 provider 可直接使用的输入。
     *
     * @param rawImages 参考图原始字节，顺序即角色默认顺序
     * @return 不可变列表，元素含归一化后的 mediaType / 尺寸 / 原始字节
     * @throws BusinessException 数量、ID、体积、格式或尺寸非法
     */
    public static List<ReferenceImageProvider.ReferenceImageInput> normalize(List<RawReferenceImage> rawImages) {
        if (rawImages == null || rawImages.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "参考图数量必须为 1~" + MAX_REFERENCES + " 张");
        }
        if (rawImages.size() > MAX_REFERENCES) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图不超过 " + MAX_REFERENCES + " 张");
        }

        List<ReferenceImageProvider.ReferenceImageInput> normalized = new ArrayList<>(rawImages.size());
        for (int index = 0; index < rawImages.size(); index++) {
            RawReferenceImage raw = rawImages.get(index);
            if (raw == null) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图不能为空");
            }
            Long pictureId = raw.pictureId();
            if (pictureId == null || pictureId <= 0) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图 ID 必须为正整数");
            }
            byte[] bytes = raw.bytes();
            if (bytes == null || bytes.length == 0) {
                throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图内容为空");
            }
            if (detectMediaType(bytes) == null) {
                throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "仅支持 PNG/JPEG/JPG 参考图");
            }
            if (bytes.length > MAX_BYTES_PER_IMAGE) {
                throw new BusinessException(ErrorCode.IMAGE_TOO_LARGE, "单张参考图不得超过 10MB");
            }

            ImageProbe probe = probe(bytes);
            validateGeometry(probe);

            normalized.add(new ReferenceImageProvider.ReferenceImageInput(
                    pictureId,
                    resolveRole(raw.role(), index),
                    probe.mediaType(),
                    bytes,
                    probe.width(),
                    probe.height()));
        }
        return List.copyOf(normalized);
    }

    /** 解析图片格式与像素尺寸；无法解析时抛 {@link ErrorCode#IMAGE_FORMAT_INVALID}。 */
    public static ImageProbe probe(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "参考图内容为空");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) {
                throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "参考图无法读取");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "仅支持 PNG/JPEG/JPG 参考图");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                return new ImageProbe(mediaTypeOf(reader.getFormatName()),
                        reader.getWidth(0), reader.getHeight(0));
            } finally {
                reader.dispose();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "参考图无法解析");
        }
    }

    /** 按魔数判定媒体类型；不在 PNG/JPEG/JPG 白名单时返回 {@code null}。 */
    public static String detectMediaType(byte[] bytes) {
        if (bytes == null || bytes.length < 3) {
            return null;
        }
        if (bytes.length >= PNG_MAGIC.length) {
            boolean png = true;
            for (int i = 0; i < PNG_MAGIC.length; i++) {
                if (bytes[i] != PNG_MAGIC[i]) {
                    png = false;
                    break;
                }
            }
            if (png) {
                return MEDIA_TYPE_PNG;
            }
        }
        if (bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8 && bytes[2] == (byte) 0xFF) {
            return MEDIA_TYPE_JPEG;
        }
        return null;
    }

    /** 原始 Base64（不带 data URI 前缀）。 */
    public static String encodeBase64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** data URI 形式，供供应商 {@code TOKENHUB_IMAGE_BASE64_FORMAT=data-uri} 使用。 */
    public static String toDataUri(String mediaType, byte[] bytes) {
        String resolved = mediaType == null || mediaType.isBlank() ? MEDIA_TYPE_PNG : mediaType;
        return "data:" + resolved + ";base64," + encodeBase64(bytes);
    }

    private static void validateGeometry(ImageProbe probe) {
        int width = probe.width();
        int height = probe.height();
        if (width < MIN_EDGE || height < MIN_EDGE || width > MAX_EDGE || height > MAX_EDGE) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "参考图边长必须在 " + MIN_EDGE + "~" + MAX_EDGE + " 之间");
        }
        if ((long) width * height > MAX_AREA) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR,
                    "参考图面积不得超过 1024x1024");
        }
    }

    private static String resolveRole(String role, int index) {
        String normalized = ReferenceBinding.normalizeRole(role);
        if (normalized == null) {
            return index == 0 ? ReferenceBinding.ROLE_SUBJECT : ReferenceBinding.ROLE_STYLE;
        }
        if (!ReferenceBinding.ALLOWED_ROLES.contains(normalized)) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "不支持的参考角色: " + role);
        }
        return normalized;
    }

    private static String mediaTypeOf(String formatName) {
        String format = formatName == null ? "" : formatName.trim().toLowerCase(Locale.ROOT);
        if (format.contains("png")) {
            return MEDIA_TYPE_PNG;
        }
        if (format.contains("jpeg") || format.equals("jpg")) {
            return MEDIA_TYPE_JPEG;
        }
        throw new BusinessException(ErrorCode.IMAGE_FORMAT_INVALID, "仅支持 PNG/JPEG/JPG 参考图");
    }
}
