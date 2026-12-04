package com.bantero.comment;

import com.bantero.actor.ActorKind;

/** 작성자 종류별 댓글 수 집계 행. */
public record KindCount(ActorKind kind, long count) {}
