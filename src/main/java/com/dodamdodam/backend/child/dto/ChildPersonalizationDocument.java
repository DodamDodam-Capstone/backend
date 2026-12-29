package com.dodamdodam.backend.child.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** 내부 조회 결과. 객체가 있으면 아이가 존재하며 문서 null은 미생성 상태다. */
public record ChildPersonalizationDocument(@JsonIgnore String personalizationDocument) {

    /** 진단 문자열에 개인화 문서 원문을 남기지 않는다. */
    @Override
    public String toString() {
        return "ChildPersonalizationDocument[personalizationDocument=[REDACTED]]";
    }
}
