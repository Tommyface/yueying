#!/usr/bin/env python3
"""离线 JVM 单测运行器（P1-16/P1-17）：不走 Gradle、不联网。

背景：本机 Gradle 缓存里没有 junit:junit 构件（只有 junit-bom 的 pom），
`./gradlew :app:testDebugUnitTest --offline` 解析不到 JUnit；且日常交付
走手动流水线、不用 Gradle 守护进程。本脚本复用手动流水线同一套缓存依赖
（build_manual.collect_deps）+ Gradle 发行包自带的 junit-4.13.2.jar，
用缓存的 kotlin-compiler-embeddable 编译「纯逻辑子集 + 全部单测」并跑
JUnitCore。GitHub CI 有网络时走标准 Gradle 路径（ci.sh --gradle）。

编译子集（不含 UI/Room 生成代码）：AppVersion、AdultDetect、Models、
Cache、RecoveryBudget、UpdateCheck、SourceAdapter、SourceContext、
StreamExtractors、RuleSelectors、MacCmsAdapter、DeclarativeAdapter、
JsonApiAdapter、RssAdapter、RulePack、Http。新增纯逻辑文件被单测
引用时，把路径加进 MAIN_SOURCES。

用法：python3 tools/run_unit_tests.py [测试类名...]（默认全部）
环境变量可覆盖：YUEYING_JDK、YUEYING_JUNIT_JAR、YUEYING_HAMCREST_JAR。
"""
import os
import pathlib
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
import build_manual as bm  # noqa: E402  复用工具链路径与依赖收集

MAIN_SOURCES = [
    "app/src/main/java/com/yueying/player/AppVersion.kt",
    "app/src/main/java/com/yueying/player/AdultDetect.kt",
    "app/src/main/java/com/yueying/player/domain/model/Models.kt",
    "app/src/main/java/com/yueying/player/data/Cache.kt",
    "app/src/main/java/com/yueying/player/data/RecoveryBudget.kt",
    "app/src/main/java/com/yueying/player/data/ProgressWriter.kt",
    "app/src/main/java/com/yueying/player/data/PrefetchGate.kt",
    "app/src/main/java/com/yueying/player/data/PreloadPolicy.kt",
    "app/src/main/java/com/yueying/player/data/FeedPolicy.kt",
    "app/src/main/java/com/yueying/player/data/PlaybackSettings.kt",
    "app/src/main/java/com/yueying/player/data/source/StreamExtractors.kt",
    "app/src/main/java/com/yueying/player/data/UpdateCheck.kt",
    "app/src/main/java/com/yueying/player/data/net/Http.kt",
    "app/src/main/java/com/yueying/player/data/source/SourceAdapter.kt",
    "app/src/main/java/com/yueying/player/data/source/SourceContext.kt",
    "app/src/main/java/com/yueying/player/data/source/StreamExtractors.kt",
    "app/src/main/java/com/yueying/player/data/source/RuleSelectors.kt",
    "app/src/main/java/com/yueying/player/data/source/MacCmsAdapter.kt",
    "app/src/main/java/com/yueying/player/data/source/DeclarativeAdapter.kt",
    "app/src/main/java/com/yueying/player/data/source/JsonApiAdapter.kt",
    "app/src/main/java/com/yueying/player/data/source/RssAdapter.kt",
    "app/src/main/java/com/yueying/player/data/source/RulePack.kt",
    "app/src/main/java/com/yueying/player/data/db/LocalSearchText.kt",
    "app/src/main/java/com/yueying/player/ui/CoverTier.kt",
]
WORK = ROOT / "build-manual/unit-tests"


def find_junit() -> tuple[pathlib.Path, pathlib.Path]:
    junit = os.environ.get("YUEYING_JUNIT_JAR")
    hamcrest = os.environ.get("YUEYING_HAMCREST_JAR")
    if junit and hamcrest:
        return pathlib.Path(junit), pathlib.Path(hamcrest)
    # 优先 Gradle 缓存里的 junit 构件，其次 Gradle 发行包 lib 自带
    cache_junit = sorted(bm.CACHE.rglob("junit-4*.jar"))
    dist = sorted((bm.HOME / "workspace/toolchains/gradle-home/wrapper/dists")
                  .rglob("lib/junit-4.13.2.jar"))
    ham = sorted((bm.HOME / "workspace/toolchains/gradle-home/wrapper/dists")
                 .rglob("lib/hamcrest-core-*.jar"))
    junit_path = cache_junit[0] if cache_junit else (dist[0] if dist else None)
    if junit_path is None or not ham:
        raise SystemExit(
            "找不到 junit/hamcrest jar：请设置 YUEYING_JUNIT_JAR 与 "
            "YUEYING_HAMCREST_JAR，或改用有网络时 ./ci.sh --gradle")
    return junit_path, ham[0]


def main() -> int:
    test_sources = sorted(
        (ROOT / "app/src/test/java").rglob("*.kt"))
    if not test_sources:
        raise SystemExit("app/src/test 下没有单测")
    classes = sorted(
        "com.yueying.player." + p.stem for p in test_sources)
    if len(sys.argv) > 1:
        classes = [c if "." in c else "com.yueying.player." + c
                   for c in sys.argv[1:]]

    deps = bm.collect_deps()
    junit, hamcrest = find_junit()
    android_jar = bm.SDK / "platforms/android-35/android.jar"
    compiler = next(bm.CACHE.rglob("kotlin-compiler-embeddable-2.0.21.jar"))
    stdlib = next(bm.CACHE.rglob("kotlin-stdlib-2.0.21.jar"))
    extra = [next(bm.CACHE.rglob("kotlinx-coroutines-core-jvm-*.jar")),
             next(bm.CACHE.rglob("trove4j-*.jar")),
             next(bm.CACHE.rglob("annotations-13*.jar"))]
    compiler_cp = ":".join(str(x) for x in [compiler, stdlib] + extra)
    classpath = os.pathsep.join(
        str(p) for p in [android_jar, junit, hamcrest] + deps)
    out = WORK / "classes"
    out.mkdir(parents=True, exist_ok=True)
    sources = [ROOT / p for p in MAIN_SOURCES] + test_sources
    print(f"compile {len(sources)} kt (main subset + tests), junit={junit.name}")
    bm.run([bm.JDK, "-Xmx768m", "-cp", compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-classpath", classpath, "-d", out,
            "-jvm-target", "17", "-no-stdlib", "-no-reflect"] + sources)
    run_cp = os.pathsep.join(
        [str(out), str(stdlib), str(junit), str(hamcrest)]
        + [str(d) for d in deps])
    print("run JUnit:", " ".join(classes))
    # user.dir=仓库根，GoldenSamplesTest 据此定位 samples/
    r = subprocess.run(
        [str(bm.JDK), "-Xmx512m", f"-Dyueying.repoRoot={ROOT}",
         "-cp", run_cp, "org.junit.runner.JUnitCore"] + classes,
        cwd=ROOT, env=bm.ENV)
    return r.returncode


if __name__ == "__main__":
    raise SystemExit(main())
