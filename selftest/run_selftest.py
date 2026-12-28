#!/usr/bin/env python3
"""离线自测：用 App 同一份适配器代码在 JVM 上跑各源列表/详情/取流。"""
import os, pathlib, subprocess, sys
sys.path.insert(0, str(pathlib.Path(__file__).parent.parent))
import build_manual as bm

ROOT = bm.ROOT
WORK = ROOT / 'selftest/build'
WORK.mkdir(parents=True, exist_ok=True)
deps = bm.collect_deps()
android_jar = bm.SDK / 'platforms/android-35/android.jar'
# L批 MainActivity 拆分后 UI 文件仍排除（原在 MainActivity.kt 内一并排除，编译集不变）
sources = [p for p in (ROOT / 'app/src/main/java').rglob('*.kt')
           if p.name not in ('MainActivity.kt', 'PlayerScreen.kt', 'WebPlayScreen.kt',
                             'Sniff.kt', 'AppDatabase.kt', 'BuiltinSources.kt', 'SourceRegistry.kt',
                             'Navigation.kt', 'YueTheme.kt', 'PasscodeSecrets.kt', 'CoverCard.kt',
                             'LibraryStore.kt', 'HomeScreen.kt', 'DetailScreen.kt',
                             'ReaderScreen.kt', 'PlayPage.kt',
                             # 后拆出的 UI 文件同样依赖被排除的 LibraryStore/SourceRegistry/Sniff
                             'HomeBootstrap.kt', 'ResolveOutcome.kt', 'Diagnostics.kt',
                             'ChallengeVerify.kt', 'RuleEditorScreen.kt',
                             # 依赖被排除的 AppDatabase(Room) 的数据层文件，适配器均不依赖
                             'UserDataStore.kt', 'LocalSearchStore.kt', 'Backup.kt',
                             'CacheAccounting.kt', 'CrossSource.kt',
                             'CrossSourceSearch.kt', 'SnapshotStore.kt')]
sources.append(ROOT / 'selftest/SelfTest.kt')
compiler = next(bm.CACHE.rglob('kotlin-compiler-embeddable-2.0.21.jar'))
stdlib = next(bm.CACHE.rglob('kotlin-stdlib-2.0.21.jar'))
extra = [next(bm.CACHE.rglob('kotlinx-coroutines-core-jvm-*.jar')),
         next(bm.CACHE.rglob('trove4j-*.jar')),
         next(bm.CACHE.rglob('annotations-13*.jar'))]
compiler_cp = ':'.join(str(x) for x in [compiler, stdlib] + extra)
classpath = os.pathsep.join(str(p) for p in [android_jar] + deps)
classes = WORK / 'classes'
bm.run([bm.JDK, '-Xmx768m', '-cp', compiler_cp,
        'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-classpath', classpath, '-d', classes, '-jvm-target', '17',
        '-no-stdlib', '-no-reflect'] + sources)
run_cp = os.pathsep.join([str(classes), str(stdlib)] + [str(d) for d in deps])
bm.run([bm.JDK, '-Xmx512m', '-cp', run_cp, 'SelfTestKt'], cwd=ROOT)
