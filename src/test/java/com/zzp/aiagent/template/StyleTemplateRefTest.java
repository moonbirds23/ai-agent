package com.zzp.aiagent.template;

import com.zzp.aiagent.domain.template.StyleTemplateRef;
import com.zzp.aiagent.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <h3>测试目的</h3>
 * 验证模板外部引用的解析：规范形态 {@code system:<code>} / {@code user:<uuid>}，以及过渡期的裸系统 code。
 *
 * <h3>关键验证点</h3>
 * - 非法形状一律 empty（读取路径不抛错、不给存在性信号）；
 * - 写入路径用 parse 显式报错；
 * - 规范 value() 永远输出带前缀形式。
 */
@DisplayName("StyleTemplateRef：模板引用解析")
@Tag("unit")
class StyleTemplateRefTest {

    @Test
    @DisplayName("规范 system: 引用")
    void parsesSystemRef() {
        StyleTemplateRef ref = StyleTemplateRef.tryParse("system:ppt-business-flat").orElseThrow();

        assertThat(ref.kind()).isEqualTo(StyleTemplateRef.Kind.SYSTEM);
        assertThat(ref.code()).isEqualTo("ppt-business-flat");
        assertThat(ref.id()).isNull();
        assertThat(ref.legacy()).isFalse();
        assertThat(ref.value()).isEqualTo("system:ppt-business-flat");
    }

    @Test
    @DisplayName("规范 user: 引用")
    void parsesUserRef() {
        UUID id = UUID.randomUUID();
        StyleTemplateRef ref = StyleTemplateRef.tryParse("user:" + id).orElseThrow();

        assertThat(ref.kind()).isEqualTo(StyleTemplateRef.Kind.USER);
        assertThat(ref.id()).isEqualTo(id);
        assertThat(ref.code()).isNull();
        assertThat(ref.value()).isEqualTo("user:" + id);
    }

    @Test
    @DisplayName("过渡期裸系统 code 按 SYSTEM 解析并标记 legacy")
    void parsesLegacyBareCode() {
        StyleTemplateRef ref = StyleTemplateRef.tryParse("ppt-business-flat").orElseThrow();

        assertThat(ref.kind()).isEqualTo(StyleTemplateRef.Kind.SYSTEM);
        assertThat(ref.code()).isEqualTo("ppt-business-flat");
        assertThat(ref.legacy()).isTrue();
        assertThat(ref.value()).isEqualTo("system:ppt-business-flat");
    }

    @Test
    @DisplayName("大小写与首尾空格不敏感")
    void isCaseAndSpaceInsensitive() {
        assertThat(StyleTemplateRef.tryParse("  SYSTEM:PPT-Business-Flat ").orElseThrow().code())
                .isEqualTo("ppt-business-flat");
        assertThat(StyleTemplateRef.tryParse(" 卡通 ")).isEmpty();
    }

    @Test
    @DisplayName("非法形状返回 empty：未知前缀、空值、多冒号、非 UUID")
    void rejectsMalformedRefs() {
        assertThat(StyleTemplateRef.tryParse(null)).isEmpty();
        assertThat(StyleTemplateRef.tryParse("")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("   ")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("system:")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("other:ppt-business-flat")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("user:not-a-uuid")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("user:" + UUID.randomUUID() + ":extra")).isEmpty();
        assertThat(StyleTemplateRef.tryParse("system:a:b")).isEmpty();
    }

    @Test
    @DisplayName("写入路径 parse 对非法引用抛 PARAMS_ERROR")
    void parseThrowsOnMalformed() {
        assertThatThrownBy(() -> StyleTemplateRef.parse("user:not-a-uuid"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("system:<code>");
        assertThatThrownBy(() -> StyleTemplateRef.user(null))
                .isInstanceOf(BusinessException.class);
    }
}
