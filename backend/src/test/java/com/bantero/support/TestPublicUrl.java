package com.bantero.support;

/** 시험 기반 클래스들이 쓰는 공개 URL(비로컬 부팅 가드 R6 의 필수 설정). 시험 리소스 application.properties 는 main 설정을 가리므로 쓰지 않는다. */
public final class TestPublicUrl {

    public static final String VALUE = "https://bantero.test";
    public static final String PROPERTY = "bantero.public-url=" + VALUE;

    private TestPublicUrl() {}
}
