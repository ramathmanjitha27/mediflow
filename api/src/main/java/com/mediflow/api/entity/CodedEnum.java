package com.mediflow.api.entity;

import java.util.Arrays;
import java.util.List;

/**
 * An enum that stands for a FHIR code. The code is what goes over the wire (JSON and query
 * parameters) and into the database.
 */
public interface CodedEnum {

    String getCode();

    /**
     * Looks up a constant by its code. Matching is exact and case-sensitive, like FHIR codes, so
     * {@code "Female"} is rejected rather than turned into {@code female}.
     *
     * <p>The exception message never contains the rejected value: free text typed into a coded
     * field can hold patient data, and this message can end up in logs.
     */
    static <E extends Enum<E> & CodedEnum> E fromCode(Class<E> type, String code) {
        for (E constant : type.getEnumConstants()) {
            if (constant.getCode().equals(code)) {
                return constant;
            }
        }
        throw new IllegalArgumentException("Unknown " + type.getSimpleName() + " code");
    }

    /** The accepted codes in declaration order, or an empty list if {@code type} is not a coded enum. */
    static List<String> codes(Class<?> type) {
        if (type == null || !type.isEnum() || !CodedEnum.class.isAssignableFrom(type)) {
            return List.of();
        }
        return Arrays.stream(type.getEnumConstants())
                .map(constant -> ((CodedEnum) constant).getCode())
                .toList();
    }
}
