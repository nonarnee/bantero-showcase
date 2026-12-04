package com.bantero.support;

import java.util.ArrayList;
import java.util.List;

/** 실험의 관찰 기록. 실행된 SQL·행 수·SQLState·최종 상태를 순서대로 남겨 표준 출력(시험 결과 XML 의 system-out)으로도 내보낸다. */
public final class Observations {

    private final String experiment;
    private final boolean quiet;
    private final List<String> lines = new ArrayList<>();

    public Observations(String experiment) {
        this(experiment, false);
    }

    /** quiet 이면 기록하지 않는다(반복 라운드의 세부 로그를 끄고 요약만 남길 때). */
    public Observations(String experiment, boolean quiet) {
        this.experiment = experiment;
        this.quiet = quiet;
    }

    public synchronized void note(String line) {
        if (quiet) {
            return;
        }
        String full = "[" + experiment + "] " + line;
        lines.add(full);
        System.out.println("[OBSERVATION] " + full);
    }

    public synchronized List<String> lines() {
        return List.copyOf(lines);
    }
}
