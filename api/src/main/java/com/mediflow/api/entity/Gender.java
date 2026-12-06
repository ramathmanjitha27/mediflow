package com.mediflow.api.entity;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** FHIR AdministrativeGender. Serialized as its lowercase FHIR code in JSON and the database. */
public enum Gender implements CodedEnum {
    MALE("male"),
    FEMALE("female"),
    OTHER("other"),
    UNKNOWN("unknown");

    private final String code;

    Gender(String code) {
        this.code = code;
    }

    @JsonValue
    @Override
    public String getCode() {
        return code;
    }

    @JsonCreator
    public static Gender fromCode(String code) {
        return CodedEnum.fromCode(Gender.class, code);
    }
}
