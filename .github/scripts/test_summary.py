#!/usr/bin/env python3
"""Gradle 테스트 결과 XML(build/test-results/test)을 읽어 GitHub 작업 요약(Markdown)을 출력한다.

실패한 테스트 이름과 메시지 앞부분을 보여 주어 로그를 열지 않고도 원인을 볼 수 있게 한다.
결과가 없으면(컴파일 실패 등) 그 사실을 적는다. 이 스크립트는 항상 종료 코드 0으로 끝난다 — 빌드 성공 여부는 Gradle 단계가 정한다.
"""
import glob
import sys
import xml.etree.ElementTree as ET


def main(directory: str) -> None:
    files = sorted(glob.glob(f"{directory}/*.xml"))
    print("## 백엔드 테스트 결과")
    if not files:
        print("\n테스트 결과 XML이 없습니다. 컴파일 실패 또는 테스트 이전 단계의 실패일 수 있습니다. 위 단계의 로그를 확인하세요.")
        return
    total = failed = skipped = 0
    rows, failures = [], []
    for path in files:
        root = ET.parse(path).getroot()
        tests, bad, skip = int(root.get("tests", 0)), int(root.get("failures", 0)) + int(root.get("errors", 0)), int(root.get("skipped", 0))
        total, failed, skipped = total + tests, failed + bad, skipped + skip
        rows.append((root.get("name", path).split(".")[-1], tests, bad, skip, root.get("time", "")))
        for case in root.findall("testcase"):
            problem = case.find("failure") if case.find("failure") is not None else case.find("error")
            if problem is not None:
                message = (problem.get("message") or problem.text or "").strip().splitlines()
                failures.append((root.get("name", ""), case.get("name", ""), message[0][:300] if message else ""))
    print(f"\n**합계: 테스트 {total}개, 실패 {failed}개, 건너뜀 {skipped}개**\n")
    print("| 클래스 | 테스트 | 실패 | 건너뜀 | 시간(초) |\n|---|---:|---:|---:|---:|")
    for name, tests, bad, skip, seconds in rows:
        print(f"| {name} | {tests} | {bad} | {skip} | {seconds} |")
    if failures:
        print("\n### 실패한 테스트")
        for cls, name, message in failures:
            print(f"- `{cls.split('.')[-1]}` — {name}\n  - {message}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "build/test-results/test")
