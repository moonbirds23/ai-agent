package com.zzp.aiagent.model.dto.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zzp.aiagent.exception.BusinessException;
import com.zzp.aiagent.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * <h3>测试目的</h3>
 * 验证 Stage G 冻结的 referenceBindings / generationMethod 契约形状：role 两值白名单
 * （T4 收敛为 SUBJECT/STYLE）、空 ID 与重复 ID 拒绝、3 张上限、默认角色映射。
 *
 * <h3>测试分类</h3>
 * 纯单元测试，无 Spring 上下文、无网络。
 */
@DisplayName("ReferenceBinding 契约校验")
class ReferenceBindingTest {

    @Nested
    @DisplayName("role 两值白名单（T4 角色收敛）")
    class RoleWhitelist {

        @Test
        @DisplayName("只接受 SUBJECT/STYLE 两个值")
        void acceptsOnlySubjectAndStyle() {
            for (String role : List.of("SUBJECT", "STYLE")) {
                assertThat(ReferenceBinding.isAllowedRole(role)).isTrue();
                List<ReferenceBinding> validated =
                        ReferenceBinding.validate(List.of(1L), List.of(new ReferenceBinding(1L, role)));
                assertThat(validated).singleElement()
                        .extracting(ReferenceBinding::role).isEqualTo(role);
            }
        }

        @Test
        @DisplayName("已下线的 COLOR/COMPOSITION 视为非法：白名单拒绝且校验报 PARAMS_ERROR")
        void retiredRolesAreRejected() {
            assertThat(ReferenceBinding.ALLOWED_ROLES)
                    .containsExactlyInAnyOrder(ReferenceBinding.ROLE_SUBJECT, ReferenceBinding.ROLE_STYLE);

            for (String role : List.of("COLOR", "COMPOSITION", "color", " composition ")) {
                assertThat(ReferenceBinding.isAllowedRole(role)).isFalse();
                assertThatThrownBy(() ->
                        ReferenceBinding.validate(List.of(1L), List.of(new ReferenceBinding(1L, role))))
                        .isInstanceOfSatisfying(BusinessException.class,
                                e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
            }
        }

        @Test
        @DisplayName("大小写与首尾空格被归一化")
        void normalizesCaseAndWhitespace() {
            List<ReferenceBinding> validated =
                    ReferenceBinding.validate(List.of(7L), List.of(new ReferenceBinding(7L, "  style ")));
            assertThat(validated).singleElement().extracting(ReferenceBinding::role).isEqualTo("STYLE");
        }

        @Test
        @DisplayName("白名单外的 role 被拒绝")
        void rejectsRoleOutsideWhitelist() {
            for (String role : List.of("FACE", "background", "SUBJECTS")) {
                assertThat(ReferenceBinding.isAllowedRole(role)).isFalse();
                assertThatThrownBy(() ->
                        ReferenceBinding.validate(List.of(1L), List.of(new ReferenceBinding(1L, role))))
                        .isInstanceOfSatisfying(BusinessException.class,
                                e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
            }
        }

        @Test
        @DisplayName("空白 role 回落到默认角色而不是报错")
        void blankRoleFallsBackToDefault() {
            List<ReferenceBinding> validated = ReferenceBinding.validate(
                    List.of(1L, 2L),
                    Arrays.asList(new ReferenceBinding(1L, " "), new ReferenceBinding(2L, null)));
            assertThat(validated).extracting(ReferenceBinding::role)
                    .containsExactly("SUBJECT", "STYLE");
        }
    }

    @Nested
    @DisplayName("ID 数量与重复校验")
    class IdValidation {

        @Test
        @DisplayName("空 ID 被拒绝")
        void rejectsNullId() {
            assertThatThrownBy(() -> ReferenceBinding.validate(
                    Arrays.asList(1L, null), null))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }

        @Test
        @DisplayName("非正 ID 被拒绝")
        void rejectsNonPositiveId() {
            assertThatThrownBy(() -> ReferenceBinding.validate(List.of(0L), null))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> ReferenceBinding.validate(List.of(-3L), null))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("重复 ID 被拒绝（同时作用于 referencePictureIds 与 bindings）")
        void rejectsDuplicateIds() {
            assertThatThrownBy(() -> ReferenceBinding.validate(List.of(1L, 1L), null))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));

            assertThatThrownBy(() -> ReferenceBinding.validate(
                    List.of(1L, 2L),
                    List.of(new ReferenceBinding(1L, "SUBJECT"), new ReferenceBinding(1L, "STYLE"))))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }

        @Test
        @DisplayName("1~3 张通过，超过 3 张被拒绝")
        void enforcesUpperBoundOfThree() {
            assertThat(ReferenceBinding.validate(List.of(1L), null)).hasSize(1);
            assertThat(ReferenceBinding.validate(List.of(1L, 2L), null)).hasSize(2);
            assertThat(ReferenceBinding.validate(List.of(1L, 2L, 3L), null)).hasSize(3);

            assertThatThrownBy(() -> ReferenceBinding.validate(List.of(1L, 2L, 3L, 4L), null))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }
    }

    @Nested
    @DisplayName("默认角色与一一对应")
    class DefaultsAndConsistency {

        @Test
        @DisplayName("不传 bindings 时第一张 SUBJECT、其余 STYLE")
        void appliesDefaultRoleMapping() {
            List<ReferenceBinding> validated = ReferenceBinding.validate(List.of(11L, 12L, 13L), null);
            assertThat(validated).extracting(ReferenceBinding::pictureId)
                    .containsExactly(11L, 12L, 13L);
            assertThat(validated).extracting(ReferenceBinding::role)
                    .containsExactly("SUBJECT", "STYLE", "STYLE");
        }

        @Test
        @DisplayName("无参考图时返回空列表，且不接受孤立 bindings")
        void emptyReferencesProduceEmptyBindings() {
            assertThat(ReferenceBinding.validate(null, null)).isEmpty();
            assertThat(ReferenceBinding.validate(List.of(), List.of())).isEmpty();

            assertThatThrownBy(() -> ReferenceBinding.validate(null, List.of(new ReferenceBinding(1L, "SUBJECT"))))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }

        @Test
        @DisplayName("bindings 数量与 ID 数量不一致被拒绝")
        void rejectsSizeMismatch() {
            assertThatThrownBy(() -> ReferenceBinding.validate(
                    List.of(1L, 2L), List.of(new ReferenceBinding(1L, "SUBJECT"))))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("bindings 顺序无关，但 ID 集合必须完全一致")
        void requiresSameIdSet() {
            List<ReferenceBinding> swapped = ReferenceBinding.validate(
                    List.of(1L, 2L),
                    List.of(new ReferenceBinding(2L, "STYLE"), new ReferenceBinding(1L, "SUBJECT")));
            assertThat(swapped).extracting(ReferenceBinding::pictureId).containsExactly(2L, 1L);

            assertThatThrownBy(() -> ReferenceBinding.validate(
                    List.of(1L, 2L), List.of(new ReferenceBinding(1L, "SUBJECT"), new ReferenceBinding(9L, "STYLE"))))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(ErrorCode.PARAMS_ERROR.getCode()));
        }

        @Test
        @DisplayName("生成方式常量与契约一致")
        void generationMethodConstantsMatchContract() {
            assertThat(ChatRequest.GENERATION_METHOD_AUTO).isEqualTo("AUTO");
            assertThat(ChatRequest.GENERATION_METHOD_TEXT_TO_IMAGE).isEqualTo("TEXT_TO_IMAGE");
            assertThat(ChatRequest.GENERATION_METHOD_REFERENCE_IMAGE).isEqualTo("REFERENCE_IMAGE");
        }
    }

    @Nested
    @DisplayName("ChatRequest JSON 映射（新增字段不破坏旧调用）")
    class JsonMapping {

        private final ObjectMapper mapper = new ObjectMapper();

        @Test
        @DisplayName("新增字段可反序列化，且与既有字段共存")
        void deserializesNewFields() throws Exception {
            ChatRequest request = mapper.readValue("""
                    {"message":"生成一张图","chatId":"c-1","generationMode":false,
                     "mode":"image_generation","referencePictureIds":[1,2],
                     "referenceBindings":[{"pictureId":1,"role":"SUBJECT"},{"pictureId":2,"role":"STYLE"}],
                     "saveGeneratedToGallery":true,"generationMethod":"REFERENCE_IMAGE"}
                    """, ChatRequest.class);

            assertThat(request.referencePictureIds()).containsExactly(1L, 2L);
            assertThat(request.referenceBindings())
                    .extracting(ReferenceBinding::pictureId, ReferenceBinding::role)
                    .containsExactly(tuple(1L, "SUBJECT"), tuple(2L, "STYLE"));
            assertThat(request.generationMethod()).isEqualTo("REFERENCE_IMAGE");
            assertThat(request.saveGeneratedToGallery()).isTrue();
        }

        @Test
        @DisplayName("旧请求体（不含新字段）仍可反序列化，新字段为 null")
        void deserializesLegacyPayload() throws Exception {
            ChatRequest request = mapper.readValue(
                    "{\"message\":\"hi\",\"chatId\":\"c-2\",\"mode\":\"chat\"}", ChatRequest.class);

            assertThat(request.message()).isEqualTo("hi");
            assertThat(request.chatId()).isEqualTo("c-2");
            assertThat(request.referenceBindings()).isNull();
            assertThat(request.generationMethod()).isNull();
        }

        @Test
        @DisplayName("序列化输出包含新字段")
        void serializesNewFields() throws Exception {
            ChatRequest request = new ChatRequest("hi", "c-3", null, null, null, "chat", null, null, null, null, null,
                    List.of(new ReferenceBinding(5L, "STYLE")), "AUTO");

            String json = mapper.writeValueAsString(request);

            assertThat(json).contains("\"referenceBindings\":[{\"pictureId\":5,\"role\":\"STYLE\"}]")
                    .contains("\"generationMethod\":\"AUTO\"");
        }
    }
}
