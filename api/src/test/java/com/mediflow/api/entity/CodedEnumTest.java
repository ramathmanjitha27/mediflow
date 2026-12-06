package com.mediflow.api.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CodedEnumTest {

    @Test
    void looksUpConstantsByTheirExactCode() {
        assertThat(Gender.fromCode("female")).isEqualTo(Gender.FEMALE);
        assertThat(AppointmentStatus.fromCode("booked")).isEqualTo(AppointmentStatus.BOOKED);
    }

    @Test
    void matchingIsCaseSensitiveLikeFhirCodes() {
        assertThatThrownBy(() -> Gender.fromCode("Female")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AppointmentStatus.fromCode("BOOKED")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsEmptyAndNullCodes() {
        assertThatThrownBy(() -> Gender.fromCode("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Gender.fromCode(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void errorMessageNeverContainsTheRejectedValue() {
        assertThatThrownBy(() -> Gender.fromCode("zz-sentinel-42"))
                .hasMessage("Unknown Gender code")
                .message().doesNotContain("zz-sentinel-42");
    }

    @Test
    void listsCodesInDeclarationOrder() {
        assertThat(CodedEnum.codes(Gender.class)).containsExactly("male", "female", "other", "unknown");
        assertThat(CodedEnum.codes(AppointmentStatus.class)).containsExactly("booked", "cancelled", "fulfilled");
    }

    @Test
    void otherTypesHaveNoCodes() {
        assertThat(CodedEnum.codes(String.class)).isEmpty();
        assertThat(CodedEnum.codes(java.time.DayOfWeek.class)).isEmpty();
        assertThat(CodedEnum.codes(null)).isEmpty();
    }
}
