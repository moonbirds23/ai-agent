package com.zzp.aiagent.api.tokenhub;

import com.zzp.aiagent.api.tokenhub.ReferenceImageNormalizer.RawReferenceImage;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import com.zzp.aiagent.service.ReferenceImageProvider.ReferenceImageInput;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <h3>测试目的</h3>
 * 验证参考图归一化层对 G0 冻结规则的执行：数量 1~3、单张 ≤10MB、格式 PNG/JPEG/JPG、
 * 边长 512~2048、面积 ≤1024x1024，以及非法输入在调用供应商前被拒绝。
 *
 * <h3>测试分类</h3>
 * 纯单元测试，无 Spring 上下文、无网络。
 */
@DisplayName("ReferenceImageNormalizer 归一化与校验")
class ReferenceImageNormalizerTest {

    private static final long MB = 1024L * 1024;

    @Nested
    @DisplayName("数量校验")
    class CountValidation {

        @Test
        @DisplayName("空/null 输入被拒绝")
        void rejectsEmptyInput() {
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(null), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of()), ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("1~3 张通过，4 张被拒绝")
        void acceptsUpToThree() {
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, "SUBJECT", png(512, 512))))).hasSize(1);
            assertThat(ReferenceImageNormalizer.normalize(List.of(
                    raw(1L, null, png(512, 512)),
                    raw(2L, null, png(512, 512)),
                    raw(3L, null, png(512, 512))))).hasSize(3);

            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(
                    raw(1L, null, png(512, 512)),
                    raw(2L, null, png(512, 512)),
                    raw(3L, null, png(512, 512)),
                    raw(4L, null, png(512, 512)))), ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("空元素 / 空 ID / 空字节被拒绝")
        void rejectsNullElementsAndIds() {
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    Arrays.asList((RawReferenceImage) null)), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(raw(null, null, png(512, 512)))), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(raw(0L, null, png(512, 512)))), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(raw(1L, null, new byte[0]))), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(new RawReferenceImage(1L, null, null))), ErrorCode.PARAMS_ERROR);
        }
    }

    @Nested
    @DisplayName("格式白名单")
    class FormatWhitelist {

        @Test
        @DisplayName("PNG 与 JPEG 通过，媒体类型被归一化")
        void acceptsPngAndJpeg() {
            List<ReferenceImageInput> png = ReferenceImageNormalizer.normalize(
                    List.of(raw(1L, null, png(512, 512))));
            assertThat(png).singleElement().extracting(ReferenceImageInput::mediaType).isEqualTo("image/png");

            List<ReferenceImageInput> jpeg = ReferenceImageNormalizer.normalize(
                    List.of(raw(1L, null, jpeg(512, 512))));
            assertThat(jpeg).singleElement().extracting(ReferenceImageInput::mediaType).isEqualTo("image/jpeg");
        }

        @Test
        @DisplayName("非图片字节与白名单外格式被拒绝")
        void rejectsNonImageBytes() {
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(raw(1L, null, "not an image".getBytes()))), ErrorCode.IMAGE_FORMAT_INVALID);
            // GIF 魔数：不在 PNG/JPEG/JPG 白名单内
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                    List.of(raw(1L, null, "GIF89a".getBytes()))), ErrorCode.IMAGE_FORMAT_INVALID);
            assertThat(ReferenceImageNormalizer.detectMediaType("GIF89a".getBytes())).isNull();
        }

        @Test
        @DisplayName("Base64 与 data URI 编码正确")
        void encodesBase64AndDataUri() {
            byte[] bytes = png(512, 512);
            assertThat(ReferenceImageNormalizer.encodeBase64(bytes))
                    .isEqualTo(Base64.getEncoder().encodeToString(bytes));
            assertThat(ReferenceImageNormalizer.toDataUri("image/png", bytes))
                    .isEqualTo("data:image/png;base64," + Base64.getEncoder().encodeToString(bytes));
        }
    }

    @Nested
    @DisplayName("体积与尺寸边界")
    class SizeAndGeometry {

        @Test
        @DisplayName("单张超过 10MB 被拒绝")
        void rejectsOversizedImage() {
            byte[] tooLarge = new byte[(int) (10 * MB + 1)];
            System.arraycopy(ReferenceImageNormalizerTest.pngMagic(), 0, tooLarge, 0, 8);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(raw(1L, null, tooLarge))),
                    ErrorCode.IMAGE_TOO_LARGE);
        }

        @Test
        @DisplayName("恰好 10MB 通过体积校验（进而在格式解析阶段被拒绝，而非体积码）")
        void acceptsExactlyTenMegabytesAtBoundary() {
            byte[] boundary = new byte[(int) (10 * MB)];
            System.arraycopy(ReferenceImageNormalizerTest.pngMagic(), 0, boundary, 0, 8);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(raw(1L, null, boundary))),
                    ErrorCode.IMAGE_FORMAT_INVALID);
        }

        @Test
        @DisplayName("边长 512 通过、511 被拒绝")
        void enforcesMinEdge() {
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(512, 1024))))).hasSize(1);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(511, 1024)))),
                    ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("边长 2048 通过、2049 被拒绝")
        void enforcesMaxEdge() {
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(2048, 512))))).hasSize(1);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(2049, 512)))),
                    ErrorCode.PARAMS_ERROR);
        }

        @Test
        @DisplayName("面积边界：1024x1024 与 2048x512 通过，2048x513 被拒绝")
        void enforcesAreaLimit() {
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(1024, 1024))))).hasSize(1);
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(2048, 512))))).hasSize(1);
            assertBusinessCode(() -> ReferenceImageNormalizer.normalize(List.of(raw(1L, null, png(2048, 513)))),
                    ErrorCode.PARAMS_ERROR);
        }
    }

    @Nested
    @DisplayName("角色归一化")
    class RoleNormalization {

        @Test
        @DisplayName("首图默认 SUBJECT，其余默认 STYLE")
        void appliesDefaultRoles() {
            List<ReferenceImageInput> normalized = ReferenceImageNormalizer.normalize(List.of(
                    raw(1L, null, png(512, 512)),
                    raw(2L, "  ", png(512, 512))));
            assertThat(normalized).extracting(ReferenceImageInput::role).containsExactly("SUBJECT", "STYLE");
        }

        @Test
        @DisplayName("显式 role 被去空格大写归一化")
        void normalizesRole() {
            assertThat(ReferenceImageNormalizer.normalize(List.of(raw(1L, " style ", png(512, 512)))))
                    .singleElement().extracting(ReferenceImageInput::role).isEqualTo("STYLE");
        }

        @Test
        @DisplayName("T4 角色收敛：已下线的 COLOR/COMPOSITION 与任何未知角色都在归一化期拒绝")
        void rejectsRetiredAndUnknownRoles() {
            for (String role : List.of("color", "COMPOSITION", "FACE")) {
                assertBusinessCode(() -> ReferenceImageNormalizer.normalize(
                        List.of(raw(1L, role, png(512, 512)))), ErrorCode.PARAMS_ERROR);
            }
        }
    }

    @Nested
    @DisplayName("归一化产物")
    class NormalizedOutput {

        @Test
        @DisplayName("保留原始字节并携带探测到的尺寸")
        void keepsBytesAndDimensions() {
            byte[] bytes = png(800, 600);
            List<ReferenceImageInput> normalized = ReferenceImageNormalizer.normalize(
                    List.of(raw(42L, "SUBJECT", bytes)));

            assertThat(normalized).singleElement().satisfies(input -> {
                assertThat(input.pictureId()).isEqualTo(42L);
                assertThat(input.role()).isEqualTo("SUBJECT");
                assertThat(input.mediaType()).isEqualTo("image/png");
                assertThat(input.bytes()).isEqualTo(bytes);
                assertThat(input.width()).isEqualTo(800);
                assertThat(input.height()).isEqualTo(600);
            });
        }

        @Test
        @DisplayName("probe 对无效字节抛稳定格式错误")
        void probeRejectsInvalidBytes() {
            assertBusinessCode(() -> ReferenceImageNormalizer.probe(new byte[0]), ErrorCode.PARAMS_ERROR);
            assertBusinessCode(() -> ReferenceImageNormalizer.probe("xx".getBytes()), ErrorCode.IMAGE_FORMAT_INVALID);
        }
    }

    private static RawReferenceImage raw(Long pictureId, String role, byte[] bytes) {
        return new RawReferenceImage(pictureId, role, bytes);
    }

    private static void assertBusinessCode(ThrowingRunnable runnable, ErrorCode expected) {
        assertThatThrownBy(runnable::run)
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(expected.getCode()));
    }

    interface ThrowingRunnable {
        void run();
    }

    static byte[] pngMagic() {
        return new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    }

    static byte[] png(int width, int height) {
        return encode("png", width, height);
    }

    static byte[] jpeg(int width, int height) {
        return encode("jpg", width, height);
    }

    private static byte[] encode(String format, int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, format, out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
