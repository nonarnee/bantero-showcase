package com.bantero.comment;

import java.util.UUID;

/** 원댓글별 답글 수(삭제된 자리표시자 포함). */
public record RootReplyCount(UUID rootId, long count) {}
