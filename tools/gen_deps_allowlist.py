#!/usr/bin/env python3
"""生成 deps-allowlist.txt（S 批，评审 #2）。

背景：build_manual 旧版按包名前缀扫整个 Gradle 缓存靠黑名单排除，
缓存里多任何 androidx 构件就进包，多版本靠字符串字典序选"最高"。
现构建只取 allowlist 内构件（坐标+文件名+sha256 钉死，见
build_manual.load_allowlist），本脚本负责在有意改依赖后重新生成：

1. 用旧扫描逻辑（build_manual._scan_cache_deps）枚举当前缓存中
   会被打包的构件及其来源文件；
2. 剔除 EXCLUDED 中已确认悬空/仅构建期构件；
3. 写出排序后的清单。生成后必须人工审查 diff 再提交——
   新增构件意味着包体变化，删除构件意味着可能运行时缺类。

用法：python3 tools/gen_deps_allowlist.py
"""
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
import build_manual as bm  # noqa: E402

# 已确认不进正式包的构件（S 批核查，坐标 group:artifact）：
EXCLUDED = {
    # 全仓零 ViewModel 使用，已从 build.gradle.kts/libs.versions.toml 删除
    "androidx.lifecycle:lifecycle-viewmodel-compose",
    "androidx.lifecycle:lifecycle-viewmodel-compose-android",
    # 只供 @Preview 调试，已改 debugImplementation，不进正式包
    "androidx.compose.ui:ui-tooling-preview",
    "androidx.compose.ui:ui-tooling-preview-android",
    # Compose 编译器插件，构建期由 -Xplugin 直接引用，不应 dex 进包
    # （旧扫描误收，约 0.9MB）
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable",
    # 以下 9 个为 2026-12-27 隐患复查剔除的误收构件：逐一核对
    # Gradle 底包（app-debug.apk）dex 均无其类，源码与 dex 引用
    # 亦无（room-migration 的 Migration 类在 room-runtime 内，
    # 该 jar 只是 schema bundle 工具且引用 gson）：
    # KSP/AGP 构建期 classpath 构件
    "org.jetbrains.kotlin:kotlin-reflect",       # 1935 类 / 3.2MB jar
    "com.google.code.gson:gson",
    "com.google.flatbuffers:flatbuffers-java",
    "androidx.room:room-migration",
    "com.squareup:javawriter",
    "com.google.auto.value:auto-value-annotations",
    # Guava 注解依赖：AGP 不 dex 进包，且缓存版本与 guava
    # 元数据要求（error_prone 2.28 / j2objc 3.0 / checker-qual
    # 3.43，后者缓存甚至没有）不一致，纯注解缺失运行时无害
    "com.google.code.findbugs:jsr305",
    "com.google.errorprone:error_prone_annotations",
    "com.google.j2objc:j2objc-annotations",
    # AGP 构建期注解（android.annotation.* 桩）：旧扫描因文件名
    # 与 org.jetbrains:annotations 同名互相覆盖而未暴露，扫描键
    # 改为 group:artifact 后浮现，同样不进包
    "com.google.android:annotations",
}
# 注意：material-icons-core 不在此列——YueIcons 实际复用 17 个
# Icons.Filled 核心图标，评审误判为悬空，删除会编译失败。


def main() -> int:
    scanned = bm._scan_cache_deps()
    entries = {}
    excluded_found = []
    for jar_name, (_jar_path, source) in sorted(scanned.items()):
        # 缓存路径：files-2.1/<group>/<artifact>/<version>/<hash>/<file>
        rel = source.relative_to(bm.CACHE)
        if len(rel.parts) != 5:
            print(f"FAIL: 无法解析坐标 {source}", file=sys.stderr)
            return 1
        group, artifact, version, _hash, filename = rel.parts
        coord = f"{group}:{artifact}:{version}"
        if f"{group}:{artifact}" in EXCLUDED:
            excluded_found.append(coord)
            continue
        if coord in entries and entries[coord][0] != filename:
            print(f"FAIL: 同坐标多文件 {coord}: "
                  f"{entries[coord][0]} vs {filename}", file=sys.stderr)
            return 1
        entries[coord] = (filename, bm._sha256(source))

    lines = [
        "# 悦影手动构建依赖 allowlist（S 批，评审 #2）：坐标 文件名 sha256",
        "# build_manual 只打包清单内构件，缺失/哈希不一致直接失败。",
        "# 改依赖后跑 python3 tools/gen_deps_allowlist.py 重新生成并审查 diff。",
        "# 已剔除悬空/构建期/注解构件见 tools/gen_deps_allowlist.py EXCLUDED",
        "# （含 kotlin-reflect/gson/flatbuffers/room-migration 等 9 个误收构件，",
        "# 2026-12-27 隐患复查：Gradle 底包 dex 无其类，纯包体浪费）。",
    ]
    for coord in sorted(entries):
        filename, sha = entries[coord]
        lines.append(f"{coord} {filename} sha256={sha}")
    bm.ALLOWLIST.write_text("\n".join(lines) + "\n")
    print(f"deps-allowlist.txt 已生成：{len(entries)} 个构件，"
          f"剔除 {len(excluded_found)} 个：{', '.join(sorted(excluded_found))}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
