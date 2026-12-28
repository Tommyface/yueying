#!/usr/bin/env python3
"""手动编译流水线：不用 Gradle 守护进程，本地离线出 APK。
复用 Gradle 已缓存的依赖 jar/aar 与现有 APK 的资源/manifest，
重编 App Kotlin 源码 -> d8 -> 替换 dex/assets -> 签名。

S 批收口（评审 #2/#6）：
- 依赖只取 deps-allowlist.txt 清单内构件（坐标+文件名+sha256 钉死），
  缓存里多任何构件都不会进包，缺失/哈希不一致直接失败；
  改依赖后跑 python3 tools/gen_deps_allowlist.py 重新生成并审查 diff。
- res 中间产物缺失默认失败（旧行为 WARN 沿用底包资源仍出 APK，
  新 res 静默不生效），--allow-stale-res 显式放行。
- Room generated 与 room-impl/ 副本做哈希校验，不一致默认失败
  （旧行为只看 local_items 子串，同标记旧 DAO 静默使用），
  --allow-room-mismatch 显式放行；另做实体/impl 一致性门禁
  （索引期望集/identity hash/版本/迁移链，防 v4.5 式校验闪退）。
- 构建前跑源清单契约校验 tools/check_sources.py。

构建隐患复查（2026-12-27）收口：
- allowlist 曾误收 9 个构建期/注解构件（kotlin-reflect、gson、
  flatbuffers、room-migration bundle、javawriter、auto-value、
  jsr305、error_prone、j2objc：Gradle 底包 dex 均无其类），
  已剔除并写入 gen_deps_allowlist EXCLUDED 防再生；
- 源码 manifest 的 application/activity 属性全量同步到打包
  manifest（旧版只注入权限+icon，theme/configChanges/cutout
  静默丢失）；二进制 patch 同步补齐全量 configChanges 与 cutout；
- 组装不再继承底包的 services/lib/.version 等文件（旧版底包
  services 遮蔽 deps 合并结果、已移除库的 .version 残留），
  改由 allowlist 构件重新生成；
- d8 后做 dex 缺类门禁（引用类型 vs 定义类型），allowlist
  误删运行时类时构建期失败，不等真机 NoClassDefFoundError；
- 签名证书指纹钉死，keystore 缺失/被换直接失败（旧版缺失时
  静默生成新 keystore，产出无法覆盖安装的包）。
"""
import argparse, hashlib, io, os, pathlib, re, shutil, struct, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).parent
HOME = pathlib.Path.home()
JDK = HOME / 'workspace/toolchains/jdk17/bin/java'
SDK = HOME / 'workspace/toolchains/android-sdk'
BT = SDK / 'build-tools/35.0.0'
CACHE = HOME / 'workspace/toolchains/gradle-home/caches/modules-2/files-2.1'
WORK = ROOT / 'build-manual'
BASE_APK = ROOT / 'app/build/outputs/apk/debug/app-debug.apk'
OUT_APK = ROOT / 'build-manual/yueying-manual.apk'
KEYSTORE = HOME / 'workspace/toolchains/yueying-debug.keystore'
ALLOWLIST = ROOT / 'deps-allowlist.txt'  # 依赖 allowlist（S 批，见文件头）

ENV = dict(os.environ, JAVA_HOME=str(HOME / 'workspace/toolchains/jdk17'),
           PATH=str(HOME / 'workspace/toolchains/jdk17/bin') + ':' + os.environ.get('PATH', ''))
def run(cmd, **kw):
    kw.setdefault('env', ENV)
    print('+', str(cmd[0]).split('/')[-1], flush=True)
    r = subprocess.run([str(c) for c in cmd], **kw)
    if r.returncode != 0:
        raise SystemExit(f'FAILED ({r.returncode}): {cmd[0]}')

def read_version():
    """版本号单一来源（P0-3）：读 version.properties，并校验生成的
    AppVersion.kt 已同步；不一致直接停，避免 UI 版本与 APK 版本分叉。"""
    props = {}
    for line in (ROOT / 'version.properties').read_text().splitlines():
        line = line.strip()
        if line and not line.startswith('#') and '=' in line:
            k, v = line.split('=', 1); props[k.strip()] = v.strip()
    name, code = props.get('versionName', ''), props.get('versionCode', '')
    if not re.fullmatch(r'\d+\.\d+\.\d+', name) or not code.isdigit():
        raise SystemExit(f'version.properties 不合法: {props}')
    # 与 tools/sync_version.py 同口径：versionCode 必须随 versionName
    # 单调（major*10000+minor*100+patch），防手改错位导致无法覆盖升级
    major, minor, patch = (int(p) for p in name.split('.'))
    if int(code) != major * 10000 + minor * 100 + patch:
        raise SystemExit(
            f'version.properties: versionCode 应为 '
            f'{major * 10000 + minor * 100 + patch}，实际 {code}')
    gen = ROOT / 'app/src/main/java/com/yueying/player/AppVersion.kt'
    text = gen.read_text() if gen.exists() else ''
    if f'NAME: String = "{name}"' not in text or f'CODE: Int = {code}' not in text:
        raise SystemExit('AppVersion.kt 与 version.properties 不一致，'
                         '请先跑 python3 tools/sync_version.py')
    return name, int(code)

ANDROID_NS = 'http://schemas.android.com/apk/res/android'

# configChanges 名称 -> 位（android.content.pm.ActivityInfo CONFIG_*）
CONFIG_CHANGES_BITS = {
    'mcc': 0x0001, 'mnc': 0x0002, 'locale': 0x0004,
    'touchscreen': 0x0008, 'keyboard': 0x0010, 'keyboardHidden': 0x0020,
    'navigation': 0x0040, 'orientation': 0x0080, 'screenLayout': 0x0100,
    'uiMode': 0x0200, 'screenSize': 0x0400, 'smallestScreenSize': 0x0800,
    'density': 0x1000, 'layoutDirection': 0x2000, 'colorMode': 0x4000,
    'fontScale': 0x40000000, 'fontWeightAdjustment': 0x80000000,
}

def _source_manifest():
    return ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()

def _android_attrs(elem):
    return {k[len(ANDROID_NS) + 2:]: v for k, v in elem.attrib.items()
            if k.startswith('{' + ANDROID_NS + '}')}

def source_config_changes_mask():
    """源码 MainActivity configChanges 全量位掩码（未知名称直接失败，
    防拼写错误静默丢位）。"""
    for act in _source_manifest().iter('activity'):
        attrs = _android_attrs(act)
        if attrs.get('name', '').endswith('MainActivity'):
            mask = 0
            for name in attrs.get('configChanges', '').split('|'):
                name = name.strip()
                if not name:
                    continue
                if name not in CONFIG_CHANGES_BITS:
                    raise SystemExit(f'未知 configChanges 名称: {name}')
                mask |= CONFIG_CHANGES_BITS[name]
            return mask
    return 0

def _set_tag_attrs(manifest, tag_pattern, attrs, what):
    """把 attrs 写入 manifest 中首个匹配的开始标签（已有同名属性替换，
    没有则插入）。打包 manifest 为 AGP 生成格式，标签跨多行。"""
    m = re.search(tag_pattern, manifest, re.S)
    if not m:
        raise SystemExit(f'打包 manifest 中找不到 {what} 标签，'
                         '中间产物与源码不一致，先跑一次 Gradle assembleDebug')
    tag = m.group(0)
    for name, value in attrs.items():
        attr = f'android:{name}="{value}"'
        if re.search(rf'android:{name}="[^"]*"', tag):
            tag = re.sub(rf'android:{name}="[^"]*"', attr, tag, count=1)
        else:
            tag = tag[:-1].rstrip() + f'\n        {attr} >'
    return manifest[:m.start()] + tag + manifest[m.end():]

def sync_source_manifest(manifest):
    """源码 manifest -> 打包 manifest 全量同步（隐患复查）：
    uses-permission/uses-feature 元素、application 全部 android 属性
    （theme/icon/roundIcon/label/usesCleartextTraffic 等）、
    MainActivity 全部 android 属性（configChanges/cutout/PiP 等）。
    旧版只注入权限与 icon，theme 与多项 configChanges、cutout
    静默丢失（冷启动主题不生效、深色/字体/密度变化重建 Activity）。
    库组件（provider/service/receiver）与 AGP 属性（debuggable、
    appComponentFactory 等）保留打包版原样。"""
    src = _source_manifest()
    for elem in src:
        if elem.tag in ('uses-permission', 'uses-feature'):
            attrs = _android_attrs(elem)
            name = attrs.get('name', '')
            if f'android:name="{name}"' in manifest:
                continue
            attr_text = ' '.join(f'android:{k}="{v}"'
                                 for k, v in attrs.items())
            manifest = manifest.replace(
                '<application',
                f'<{elem.tag} {attr_text} />\n    <application', 1)
            print(f'manifest: injected {elem.tag}', name)
    app = src.find('application')
    if app is not None:
        manifest = _set_tag_attrs(manifest, r'<application\b[^>]*>',
                                  _android_attrs(app), 'application')
        for act in app.iter('activity'):
            attrs = _android_attrs(act)
            if attrs.get('name', '').endswith('MainActivity'):
                # 打包版 activity name 为全限定名，源码为 .MainActivity，
                # 同步时保留打包版 name，只同步其余属性
                attrs = {k: v for k, v in attrs.items() if k != 'name'}
                manifest = _set_tag_attrs(
                    manifest,
                    r'<activity\b[^>]*android:name="[^"]*MainActivity"[^>]*>',
                    attrs, 'MainActivity')
    return manifest

# 二进制 manifest patch：给 MainActivity 加 supportsPictureInPicture/resizeableActivity/
# windowLayoutInDisplayCutoutMode 与源码全量 configChanges（底包 manifest 不重编；
# link 路径已由 sync_source_manifest 同步，此处幂等兜底 --allow-stale-res 路径）
def patch_manifest_pip(data: bytes, version_name=None, version_code=None) -> bytes:
    # 底包 manifest 的 versionCode/versionName 是旧值（如 9 / 0.3.1），
    # 必须注入 version.properties 的当前版本，否则覆盖安装与版本检查全错（P0-3）
    if version_name is None or version_code is None:
        version_name, version_code = read_version()
    # header: type(2) headerSize(2) size(4)
    assert struct.unpack_from('<H', data, 0)[0] == 3
    chunks=[]; off=8
    while off < len(data):
        typ, hsize, size = struct.unpack_from('<HHI', data, off)
        chunks.append([typ, off, size]); off += size
    # string pool = first chunk type 1
    sp = next(c for c in chunks if c[0]==1)
    typ,hsize,size = struct.unpack_from('<HHI', data, sp[1])
    scount, stylecount, flags, stringsStart, stylesStart = struct.unpack_from('<IIIII', data, sp[1]+8)
    utf8 = bool(flags & 0x100)
    offsets=[struct.unpack_from('<I', data, sp[1]+hsize+4*i)[0] for i in range(scount)]
    def get_str(i):
        p=sp[1]+stringsStart+offsets[i]
        if utf8:
            # u8len, u16len (each 1-2 bytes)
            def rd(p):
                b=data[p]
                return ((b&0x7f)<<8|data[p+1], p+2) if b&0x80 else (b, p+1)
            _,p=rd(p); ln,p=rd(p); return data[p:p+ln].decode()
        else:
            ln=struct.unpack_from('<H', data, p)[0]
            if ln & 0x8000: ln=((ln&0x7fff)<<16)|struct.unpack_from('<H',data,p+2)[0]; p+=2
            return data[p+2:p+2+ln*2].decode('utf-16-le')
    strings=[get_str(i) for i in range(scount)]
    new_names=[n for n in ('supportsPictureInPicture','resizeableActivity','windowLayoutInDisplayCutoutMode','versionCode','versionName',version_name) if n not in strings]
    # rebuild string pool appending new strings (preserve original bytes region)
    pool = bytearray(data[sp[1]:sp[1]+size])
    # strings data end
    if new_names:
        # insert offset entries: shift stringsStart by 4*len, strings region shifts too
        add_off = b''.join(struct.pack('<I', 0) for _ in new_names)  # placeholder
        insert_at = hsize + 4*scount
        pool[insert_at:insert_at] = add_off
        stringsStart += 4*len(new_names)
        if stylesStart: stylesStart += 4*len(new_names)
        # append encoded strings at end of strings region (before styles / padding): find end = max offset+len; simpler append at chunk end minus padding
        # compute current strings region end
        # append before stylesStart if any else at end (trim trailing zero padding to 4-align later)
        append_pos = stylesStart if stylesStart else len(pool)
        # strip trailing padding zeros within strings region? keep: new string offset = append_pos-stringsStart, but padding zeros would be included in offset calc only, fine
        encoded=b''; new_offsets=[]
        cur = append_pos - stringsStart
        for n in new_names:
            new_offsets.append(cur)
            if utf8:
                b=n.encode(); enc=bytes([len(b),len(b)])+b+b'\x00'
            else:
                enc=struct.pack('<H',len(n))+n.encode('utf-16-le')+b'\x00\x00'
            encoded+=enc; cur+=len(enc)
        pool[append_pos:append_pos]=encoded
        if stylesStart: stylesStart += len(encoded)
        for i,o in enumerate(new_offsets):
            struct.pack_into('<I', pool, hsize+4*(scount+i), o)
        struct.pack_into('<I', pool, 8, scount+len(new_names))
        struct.pack_into('<I', pool, 20, stringsStart)
        struct.pack_into('<I', pool, 24, stylesStart)
        # pad to 4
        while len(pool)%4: pool.append(0)
        struct.pack_into('<I', pool, 4, len(pool))
        strings += new_names
    # resource map chunk type 0x180: array of res ids per string index; append ids for new names in order of strings list
    res_ids={'supportsPictureInPicture':16844023,'resizeableActivity':16844022,'windowLayoutInDisplayCutoutMode':16844166,'versionCode':16843291,'versionName':16843292}  # version_name 值串 res id 为 0
    out_chunks=[]
    for typ,off,size in chunks:
        if typ==1:
            out_chunks.append(bytes(pool)); continue
        chunk=bytearray(data[off:off+size])
        if typ==0x180 and new_names:
            entries=(len(chunk)-8)//4
            chunk += b'\x00\x00\x00\x00' * max(0, scount-entries)
            for n in new_names: chunk += struct.pack('<I', res_ids.get(n, 0))
            struct.pack_into('<I', chunk, 4, len(chunk))
        if typ==0x102:  # start element
            # header 16 + lineNumber4 comment4 ns4 name4 attrStart2 attrSize2 attrCount2 idIdx2 classIdx2 styleIdx2
            name_idx=struct.unpack_from('<I',chunk,20)[0]
            if strings[name_idx]=='manifest':
                attrStart,attrSize,attrCount=struct.unpack_from('<HHH',chunk,24)
                existing={}
                for i in range(attrCount):
                    a=16+attrStart+i*attrSize
                    existing[strings[struct.unpack_from('<I',chunk,a+4)[0]]]=a
                # versionCode: typed int (0x10); versionName: typed string (0x03)
                if 'versionCode' in existing:
                    a=existing['versionCode']
                    struct.pack_into('<I',chunk,a+8,0xffffffff)
                    chunk[a+15]=0x10
                    struct.pack_into('<I',chunk,a+16,version_code)
                if 'versionName' in existing:
                    a=existing['versionName']; vi=strings.index(version_name)
                    struct.pack_into('<I',chunk,a+8,vi)
                    chunk[a+15]=0x03
                    struct.pack_into('<I',chunk,a+16,vi)
                add=[n for n in ('versionCode','versionName') if n not in existing]
                if add:
                    ns_idx=strings.index('http://schemas.android.com/apk/res/android')
                    ins=16+attrStart+attrCount*attrSize
                    blob=b''
                    for n in add:
                        if n=='versionCode':
                            blob+=struct.pack('<IIIHBBI', ns_idx, strings.index(n),
                                0xffffffff, 8, 0, 0x10, version_code)
                        else:
                            vi=strings.index(version_name)
                            blob+=struct.pack('<IIIHBBI', ns_idx, strings.index(n),
                                vi, 8, 0, 0x03, vi)
                    chunk[ins:ins]=blob
                    struct.pack_into('<H',chunk,28,attrCount+len(add))
                    struct.pack_into('<I',chunk,4,len(chunk))
            if strings[name_idx]=='activity':
                attrStart,attrSize,attrCount=struct.unpack_from('<HHH',chunk,24)
                # check existing / patch configChanges（源码全量位，
                # 旧版只补 screenLayout|smallestScreenSize，uiMode/
                # fontScale/locale/layoutDirection/density 静默丢失，
                # 深色/字体/密度变化会重建 Activity 打断播放）
                existing={}
                for i in range(attrCount):
                    a=16+attrStart+i*attrSize
                    ans,aname,raw=struct.unpack_from('<III',chunk,a)
                    existing[strings[aname]]=a
                    if strings[aname]=='configChanges':
                        v=struct.unpack_from('<I',chunk,a+16)[0]
                        struct.pack_into('<I',chunk,a+16,
                                         v | source_config_changes_mask())
                # (属性名, dataType, data)：PiP/resizeable 为 boolean，
                # cutout 为 enum int（shortEdges=1，与源码 manifest 一致）
                wanted=[('supportsPictureInPicture',0x12,0xffffffff),
                        ('resizeableActivity',0x12,0xffffffff),
                        ('windowLayoutInDisplayCutoutMode',0x10,1)]
                add=[w for w in wanted if w[0] not in existing]
                if add:
                    ns_idx=strings.index('http://schemas.android.com/apk/res/android')
                    ins=16+attrStart+attrCount*attrSize
                    blob=b''
                    for n,dtype,value in add:
                        # ns,name,rawValue(-1), typedValue: size8 res0 0 dataType data
                        blob+=struct.pack('<IIIHBBI', ns_idx, strings.index(n), 0xffffffff, 8, 0, dtype, value)
                    chunk[ins:ins]=blob
                    struct.pack_into('<H',chunk,28,attrCount+len(add))
                    struct.pack_into('<I',chunk,4,len(chunk))
        out_chunks.append(bytes(chunk))
    body=b''.join(out_chunks)
    return struct.pack('<HHI',3,8,8+len(body))+body


# 已移除的悬空依赖（P2-24 Navigation Compose）：缓存里仍有 aar，
# 手动流水线 glob 全缓存，必须显式排除否则仍 dex/链入 APK
EXCLUDED_ARTIFACT_PREFIXES = ('navigation-',)

def _excluded_artifact(name):
    return name.startswith(EXCLUDED_ARTIFACT_PREFIXES)

def link_resources(allow_stale_res=False):
    """把 app/src/main/res 编译并与底包资源重新 link（APK 图标等新 res）。
    底包资源来源：merged_res 的 values flats + allowlist AAR 的非 values res；
    --stable-ids 保证已有资源 ID 不变（库 R 类/已编译代码不受影响），
    新资源追加新 ID。返回 linked ap_ 路径；无 res 时返回 None。
    中间产物缺失默认失败（S 批）：旧行为 WARN 沿用底包资源仍产 APK，
    新 res/权限静默不生效是假成功；确需沿用底包时 --allow-stale-res。"""
    res_dir = ROOT / 'app/src/main/res'
    merged = ROOT / 'app/build/intermediates/merged_res/debug/mergeDebugResources'
    stable = ROOT / 'app/build/intermediates/stable_resource_ids_file/debug/processDebugResources/stableIds.txt'
    packaged = ROOT / 'app/build/intermediates/packaged_manifests/debug/processDebugManifestForPackage/AndroidManifest.xml'
    if not res_dir.exists() or not any(res_dir.rglob('*')):
        return None
    if not (merged.exists() and stable.exists() and packaged.exists()):
        missing = [str(x.relative_to(ROOT)) for x in (merged, stable, packaged)
                   if not x.exists()]
        if not allow_stale_res:
            raise SystemExit(
                'res link 中间产物缺失，拒绝沿用底包资源出假成功包：'
                + ', '.join(missing)
                + '（先跑一次 Gradle assembleDebug 生成中间产物，'
                '或显式 --allow-stale-res 沿用底包资源）')
        print('WARN: --allow-stale-res 已放行，沿用底包资源（新 res 不生效）')
        return None
    work = WORK / 'reslink'; work.mkdir(parents=True, exist_ok=True)
    # 1) 编译 app res
    compiled = work / 'compiled'; compiled.mkdir(exist_ok=True)
    run([BT / 'aapt2', 'compile', '--dir', res_dir, '-o', compiled])
    app_flats = sorted(compiled.glob('*.flat'))
    # 2) allowlist AAR 的非 values res（values 已在 merged flats 里合并好；
    # S 批：不再扫全缓存，清单外 AAR 的 res 不进包）
    aar_flats = []
    for key, aar in sorted(allowlist_aars()):
        with zipfile.ZipFile(aar) as z:
            names = [n for n in z.namelist()
                     if n.startswith('res/') and not n.endswith('/')
                     and not n.startswith('res/values')]
            if not names:
                continue
            d = work / 'aarres' / key
            for n in names:
                dest = d / n[4:]
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(z.read(n))
        out = work / 'aarflat' / (key + '.zip')
        out.parent.mkdir(exist_ok=True)
        run([BT / 'aapt2', 'compile', '--dir', d, '-o', out])
        aar_flats.append(out)
    # 3) manifest：打包版为底，源码 manifest 全量同步（权限/uses-feature/
    # application 与 MainActivity 全部属性，见 sync_source_manifest；
    # 底包 manifest 不重编，源码新增权限如 WAKE_LOCK 不注入会导致运行时
    # SecurityException：v3.7 起 setWakeMode 缺权限使所有源点播闪退，
    # theme/configChanges/cutout 不注入则静默不生效）
    manifest = sync_source_manifest(packaged.read_text())
    # 库组件完整性：allowlist AAR manifest 声明的组件/权限必须已在
    # 打包 manifest 中（中间产物来自旧依赖集时，新增库的 provider/
    # service/receiver 会静默缺失，运行时才爆）；缺失直接失败，
    # 提示重跑 Gradle 生成中间产物
    for _key, aar in sorted(allowlist_aars()):
        with zipfile.ZipFile(aar) as z:
            if 'AndroidManifest.xml' not in z.namelist():
                continue
            lib_manifest = z.read('AndroidManifest.xml').decode(
                'utf-8', 'ignore')
        for comp in re.findall(
                r'<(?:activity|service|receiver|provider)\b[^>]*'
                r'android:name="([^"]+)"', lib_manifest):
            if f'android:name="{comp}"' not in manifest:
                raise SystemExit(
                    f'库组件 {comp}（{_key}）不在打包 manifest 中，'
                    '中间产物已过期，先跑一次 Gradle assembleDebug '
                    '重新生成 merged/packaged manifest 与 res 中间产物')
        for perm in re.findall(
                r'<uses-permission[^>]*android:name="([^"]+)"',
                lib_manifest):
            if '${' in perm:
                continue  # ${applicationId} 占位符已在打包版展开
            if f'android:name="{perm}"' not in manifest:
                raise SystemExit(
                    f'库权限 {perm}（{_key}）不在打包 manifest 中，'
                    '中间产物已过期，先跑一次 Gradle assembleDebug')
    # 版本注入（P0-3）：打包版 manifest 带底包旧版本，替换/补齐为当前版本
    vname, vcode = read_version()
    if 'android:versionCode=' in manifest:
        manifest = re.sub(r'android:versionCode="[^"]*"',
                          f'android:versionCode="{vcode}"', manifest, count=1)
    else:
        manifest = manifest.replace('<manifest',
            f'<manifest android:versionCode="{vcode}"', 1)
    if 'android:versionName=' in manifest:
        manifest = re.sub(r'android:versionName="[^"]*"',
                          f'android:versionName="{vname}"', manifest, count=1)
    else:
        manifest = manifest.replace('<manifest',
            f'<manifest android:versionName="{vname}"', 1)
    print('manifest: version', vname, vcode)
    manifest_path = work / 'AndroidManifest.xml'
    manifest_path.write_text(manifest)
    # 4) link
    linked = work / 'linked.ap_'
    cmd = [BT / 'aapt2', 'link', '-o', linked,
           '-I', SDK / 'platforms/android-35/android.jar',
           '--manifest', manifest_path,
           '--stable-ids', stable,
           '--auto-add-overlay']
    for f in sorted(merged.glob('*.flat')) + aar_flats + app_flats:
        cmd += ['-R', f]
    run(cmd)
    print('res linked:', linked)
    return linked

def _sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()

def _extract_aar_classes(aar, aar_dir):
    """抽 AAR 的 classes.jar 与 libs/*.jar 到 aar_dir，返回 jar 路径列表。
    每次覆盖重抽（旧行为 dest 存在即复用，AAR 更新后会用旧 classes）。"""
    out = []
    with zipfile.ZipFile(aar) as z:
        names = z.namelist()
        if 'classes.jar' in names:
            dest = aar_dir / (aar.parent.parent.name + '-' + aar.stem + '.jar')
            dest.write_bytes(z.read('classes.jar'))
            out.append(dest)
        for n in names:
            if n.startswith('libs/') and n.endswith('.jar'):
                d2 = aar_dir / ('libs-' + aar.stem + '-' + pathlib.Path(n).name)
                d2.write_bytes(z.read(n))
                out.append(d2)
    return out

def _scan_cache_deps():
    """旧版全缓存扫描（S 批前 collect_deps 逻辑），仅供
    tools/gen_deps_allowlist.py 重新生成 allowlist 时使用，
    构建路径不再调用。返回 {jar名: (jar路径, 来源缓存文件)}，
    同一构件多版本只留数值版本最高者（生成后人工审查 diff）。"""
    jars = {}
    allow = ('androidx.', 'com.google.', 'org.jetbrains', 'com.squareup', 'io.coil-kt',
             'org.jsoup', 'com.google.guava', 'org.jspecify', 'com.google.code')
    for jar in CACHE.rglob('*.jar'):
        if not any(part.startswith(allow) for part in jar.parts):
            continue
        name = jar.name
        if _excluded_artifact(name):
            continue
        if any(s in name for s in ('sources', 'javadoc', 'kotlin-compiler', 'kotlin-daemon',
                                   'kotlin-script', 'trove', 'annotations-13', 'annotation-1.3.0', 'databinding',
                                   'room-compiler', 'symbol-processing', 'kotlin-gradle', 'kotlin-build',
                                   'kotlin-native', 'kotlin-tooling', 'kotlin-util', 'kotlin-klib',
                                   'compose-compiler-gradle', 'javapoet', 'kotlinpoet', 'auto-common',
                                   'dagger-2', 'tink', 'jimfs', 'protobuf', 'proto-google', 'core-proto',
                                   'kotlin-reflect-1.6', 'kotlin-reflect-1.8')):
            continue
        jars[name] = (jar, jar)
    aar_dir = WORK / 'aar-classes'; aar_dir.mkdir(parents=True, exist_ok=True)
    for aar in CACHE.rglob('*.aar'):
        if not any(part.startswith(('androidx.', 'com.google', 'io.coil-kt')) for part in aar.parts):
            continue
        if _excluded_artifact(aar.stem):
            continue
        try:
            for dest in _extract_aar_classes(aar, aar_dir):
                jars[dest.name] = (dest, aar)
        except Exception as e:
            # 扫描生成路径：损坏的无关缓存 AAR 只警告并点名，不静默吞
            print(f'WARN: 跳过无法读取的缓存 AAR {aar}：{e}')
    def version_key(version):
        # 数值分段比较（旧版按路径字符串字典序选"最高"版本，
        # gson 2.9.0 > 2.10.1、1.9 > 1.10 之类会选到旧版）
        parts = re.split(r'[.\-+_]', version)
        return [(0, int(p), '') if p.isdigit() else (1, 0, p)
                for p in parts]
    best = {}
    for jar_path, source in jars.values():
        # 以缓存坐标 group:artifact 为键（旧版只用文件名去版本，
        # 不同 group 的同名构件会互相覆盖）；版本取数值最高者
        rel = source.relative_to(CACHE)
        if len(rel.parts) != 5:
            continue
        group, artifact, version = rel.parts[0], rel.parts[1], rel.parts[2]
        key = (group, artifact)
        if (key not in best
                or version_key(version) > version_key(best[key][2])):
            best[key] = (jar_path, source, version)
    return {jar_path.name: (jar_path, source)
            for jar_path, source, _version in best.values()}

_ALLOWLIST_CACHE = None

def load_allowlist():
    """读 deps-allowlist.txt 并在缓存中定位、验哈希。
    每行：group:artifact:version 文件名 sha256=<hex>（# 开头为注释）。
    缺失/多份/哈希不一致一律失败（S 批：不静默换版本、不静默跳过）。
    返回 [(group, artifact, version, 缓存文件路径)]。结果进程内缓存
    （link/组装多次调用，避免重复全量哈希）。"""
    global _ALLOWLIST_CACHE
    if _ALLOWLIST_CACHE is not None:
        return _ALLOWLIST_CACHE
    if not ALLOWLIST.exists():
        raise SystemExit(f'依赖 allowlist 缺失：{ALLOWLIST}，'
                         '跑 python3 tools/gen_deps_allowlist.py 生成')
    entries = []
    seen = set()
    for lineno, line in enumerate(ALLOWLIST.read_text().splitlines(), 1):
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        parts = line.split()
        if len(parts) != 3 or not parts[2].startswith('sha256='):
            raise SystemExit(f'deps-allowlist.txt:{lineno} 格式不合法：{line!r}')
        coord, filename, sha = parts[0], parts[1], parts[2][len('sha256='):]
        bits = coord.split(':')
        if len(bits) != 3:
            raise SystemExit(f'deps-allowlist.txt:{lineno} 坐标不合法：{coord!r}')
        group, artifact, version = bits
        if coord in seen:
            raise SystemExit(f'deps-allowlist.txt:{lineno} 坐标重复：{coord}')
        seen.add(coord)
        candidates = sorted((CACHE / group / artifact / version).glob('*/' + filename))
        if len(candidates) != 1:
            raise SystemExit(
                f'allowlist 构件在缓存中找不到或有多份：{coord} {filename}'
                f'（{len(candidates)} 份），先联网跑 Gradle 拉取，'
                '或审查后重新生成 allowlist')
        path = candidates[0]
        actual = _sha256(path)
        if actual != sha:
            raise SystemExit(
                f'allowlist 构件哈希不一致：{coord} {filename}\n'
                f'  清单 {sha}\n  实际 {actual}\n'
                '缓存文件被替换/损坏，拒绝继续；确认无误后重新生成 allowlist')
        entries.append((group, artifact, version, path))
    if not entries:
        raise SystemExit('deps-allowlist.txt 为空，拒绝无依赖构建')
    _ALLOWLIST_CACHE = entries
    return entries

def allowlist_aars():
    """allowlist 中的 AAR 列表 [(artifact, 路径)]，res link 用。"""
    return [(artifact, path) for _, artifact, _, path in load_allowlist()
            if path.suffix == '.aar']

def collect_deps():
    """构建依赖 jar 列表（S 批 allowlist 驱动）：只取清单内构件，
    AAR 抽 classes.jar，jar 直用。缓存多任何构件都不进包。"""
    aar_dir = WORK / 'aar-classes'; aar_dir.mkdir(parents=True, exist_ok=True)
    jars = []
    for group, artifact, version, path in load_allowlist():
        if path.suffix == '.aar':
            try:
                extracted = _extract_aar_classes(path, aar_dir)
            except Exception as e:
                raise SystemExit(f'allowlist AAR 无法读取：{path}：{e}')
            if not extracted:
                raise SystemExit(f'allowlist AAR 无 classes.jar：{path}')
            jars += extracted
        else:
            jars.append(path)
    return sorted(jars)

def _check_room_consistency(db_kt, impl_text):
    """实体 vs 手写 impl 一致性门禁（防 v4.5/v4.6 索引校验闪退复发）。
    两处 *_Impl 哈希一致只证明副本同步，不证明与实体一致：索引
    期望集漏写、identity hash 口径写错、version/Delegate/迁移链
    脱节都会编译通过、真机开库才崩。此处逐项重算比对，任一
    不一致拒绝构建。legacy hash 按 Room 编译器算法重算（表 CREATE
    按表名排序 + 索引 legacy 串按实体声明序 + 视图串，以
    "?\\_(?)_/?" 拼接 MD5；索引串为 "CREATE  INDEX `名`ON `表`
    (`列`)" 历史格式），KSP 重生成的 impl 同样可通过（identity
    可为新算法值，legacy 必须等于重算值、master 表写入值必须
    等于 identity）。"""
    problems = []
    # 实体声明序：表名 + @Index 列
    entity_order = []          # [(table, [(cols,...), ...]), ...]
    class_table = {}
    for m in re.finditer(
            r'@Entity\(tableName\s*=\s*"(\w+)"(?:,\s*indices\s*=\s*\[(.*?)\])?\)'
            r'\s*\ndata class (\w+)', db_kt, re.S):
        table, idx_block, cls = m.group(1), m.group(2) or '', m.group(3)
        class_table[cls] = table
        idx_cols = [tuple(c.strip().strip('"') for c in cols.split(','))
                    for cols in re.findall(r'Index\(value\s*=\s*\[([^\]]+)\]\)',
                                           idx_block)]
        entity_order.append((table, idx_cols))
    entity_idx = {('index_' + table + '_' + '_'.join(cols), table, cols)
                  for table, all_cols in entity_order for cols in all_cols}
    # SchemaSql CREATE_* / INDEXES vs impl createAllTables
    schema_creates = [sql for name, sql in re.findall(
        r'const val (CREATE_\w+) =\s*\n?\s*"([^"]+)"', db_kt)
        if sql.startswith('CREATE TABLE')]
    impl_creates = re.findall(
        r'"(CREATE TABLE IF NOT EXISTS `(\w+)`[^"]+)"', impl_text)
    if schema_creates != [sql for sql, _ in impl_creates]:
        problems.append('SchemaSql CREATE_* 与 impl createAllTables 建表语句不一致')
    if {t for t, _ in entity_order} != {t for _, t in impl_creates}:
        problems.append('实体表集与 impl 建表表集不一致')
    def parse_create_index(text):
        out = set()
        for name, table, cols in re.findall(
                r'CREATE (?:UNIQUE )?INDEX IF NOT EXISTS `(\w+)`\s*ON `(\w+)`'
                r' \(([^)]+)\)', text):
            out.add((name, table, tuple(
                c.strip().strip('`').split()[0] for c in cols.split(','))))
        return out
    indexes_block = re.search(r'val INDEXES[^\n]*\n(.*?)\n    \)', db_kt, re.S)
    schema_idx = parse_create_index(indexes_block.group(1)) if indexes_block else set()
    impl_idx = parse_create_index(impl_text)
    validate_idx = {(name, tuple(c.strip().strip('"') for c in cols.split(',')))
                    for name, cols, orders in re.findall(
                        r'TableInfo\.Index\("(\w+)", false, listOf\(([^)]+)\),'
                        r' listOf\(([^)]+)\)\)', impl_text)
                    if all(o.strip().strip('"') == 'ASC'
                           for o in orders.split(','))}
    if entity_idx != schema_idx:
        problems.append(f'实体 @Index 与 SchemaSql.INDEXES 不一致：'
                        f'{sorted(entity_idx ^ schema_idx)}')
    if entity_idx != impl_idx:
        problems.append(f'实体 @Index 与 impl CREATE INDEX 不一致：'
                        f'{sorted(entity_idx ^ impl_idx)}')
    if {(n, c) for n, _, c in entity_idx} != validate_idx:
        problems.append('实体 @Index 与 impl onValidateSchema 期望集不一致'
                        '（v4.5 闪退同类）：'
                        f'{sorted({(n, c) for n, _, c in entity_idx} ^ validate_idx)}')
    # version / Delegate / 迁移链
    version = int(re.search(r'version\s*=\s*(\d+)', db_kt).group(1))
    delegate = re.search(r'Delegate\((\d+)\)', impl_text)
    if not delegate or int(delegate.group(1)) != version:
        problems.append(f'@Database version={version} 与 impl Delegate 不一致')
    chain = [(int(a), int(b)) for a, b in re.findall(
        r'MIGRATION_(\d+)_(\d+)',
        re.search(r'ALL_MIGRATIONS.*?arrayOf\(([^)]+)\)', db_kt, re.S).group(1))]
    if chain != [(v, v + 1) for v in range(1, version)]:
        problems.append(f'迁移链不连续或未达 version={version}：{chain}')
    # InvalidationTracker 表序 = @Database entities 序
    db_entities = [class_table[c] for c in re.findall(
        r'(\w+Entity)::class',
        re.search(r'entities\s*=\s*\[(.*?)\]', db_kt, re.S).group(1))]
    tracker = re.search(r'InvalidationTracker\(this,[^)]*?((?:"\w+",?\s*)+)\)',
                        impl_text)
    tracker_tables = re.findall(r'"(\w+)"', tracker.group(1)) if tracker else []
    if tracker_tables != db_entities:
        problems.append(f'InvalidationTracker 表集/序不一致：{tracker_tables}')
    # identity / legacy hash
    by_table = {t: sql for sql, t in impl_creates}
    legacy_parts = [by_table[t] for t in sorted(by_table)]
    for table, all_cols in entity_order:
        for cols in all_cols:
            name = 'index_' + table + '_' + '_'.join(cols)
            legacy_parts.append(
                f'CREATE  INDEX `{name}`ON `{table}` ('
                + ', '.join(f'`{c}`' for c in cols) + ')')
    legacy = hashlib.md5('?\\_(?)_/?'.join(legacy_parts).encode()).hexdigest()
    hashes = re.search(r'\},\s*"([0-9a-f]{32})",\s*"([0-9a-f]{32})"\)', impl_text)
    master = re.search(r"room_master_table \(id,identity_hash\) VALUES\(42,"
                       r" '([0-9a-f]{32})'\)", impl_text)
    if not hashes or hashes.group(2) != legacy:
        problems.append(f'impl legacy hash 与编译器算法重算不一致：'
                        f'impl={hashes.group(2) if hashes else None} 重算={legacy}')
    if not hashes or not master or master.group(1) != hashes.group(1):
        problems.append('impl room_master_table 写入 hash 与 identity hash 不一致')
    if problems:
        raise SystemExit('Room 实体/impl 一致性门禁失败，拒绝构建：\n- '
                         + '\n- '.join(problems)
                         + '\n（同步 AppDatabase.kt 与两处 *_Impl，见文件头注）')
    print(f'room impl: 实体/impl 一致性门禁通过 '
          f'(v{version}, {len(entity_order)} 表, {len(entity_idx)} 索引, '
          f'legacy={legacy})')

def room_impl_sources(allow_mismatch=False):
    """Room 生成源码选择 + 哈希校验（S 批，评审 #6）。
    手动流水线不跑 KSP：generated 与 room-impl/ 副本必须逐文件哈希
    一致（改实体时两处同步是既有纪律），不一致默认失败，不再只看
    local_items 子串静默用旧 DAO；generated 缺失（clean 后）回退
    room-impl/。另做实体/impl 一致性门禁（_check_room_consistency），
    防两处同步过期或期望集/hash 写错。--allow-room-mismatch 只放行
    两处副本哈希不一致（用 generated），一致性门禁不放行。"""
    gen_dir = ROOT / 'app/build/generated/ksp/debug/kotlin'
    fallback = sorted((ROOT / 'room-impl').glob('*_Impl.kt'))
    if not fallback:
        raise SystemExit('room-impl/ 副本缺失，无法校验/回退 Room 生成代码')
    gen_by_name = {p.name: p for p in gen_dir.rglob('*_Impl.kt')}
    if not gen_by_name:
        print(f'room impl: generated 缺失，回退 room-impl/ {len(fallback)} files')
        chosen = fallback
    else:
        problems = []
        for fb in fallback:
            gen = gen_by_name.get(fb.name)
            if gen is None:
                problems.append(f'{fb.name} generated 缺失')
            elif _sha256(gen) != _sha256(fb):
                problems.append(f'{fb.name} 哈希不一致')
        extra = sorted(set(gen_by_name) - {p.name for p in fallback})
        if extra:
            problems.append('generated 多出 ' + ', '.join(extra))
        if problems and not allow_mismatch:
            raise SystemExit(
                'Room generated 与 room-impl/ 不一致，拒绝静默使用：'
                + '；'.join(problems)
                + '（改实体后同步两处 *_Impl，或显式 --allow-room-mismatch）')
        if problems:
            print('WARN: --allow-room-mismatch 已放行：' + '；'.join(problems))
        chosen = sorted(gen_by_name.values())
        print(f'room impl: generated 与 room-impl/ 哈希一致 {len(chosen)} files')
    # 实体 vs impl 一致性门禁：两处同步过期/期望集/hash 写错时兜底
    db_kt = (ROOT / 'app/src/main/java/com/yueying/player/data/db/'
             'AppDatabase.kt').read_text(encoding='utf-8')
    impl = next(p for p in chosen if p.name == 'AppDatabase_Impl.kt')
    _check_room_consistency(db_kt, impl.read_text(encoding='utf-8'))
    return chosen

# dex 缺类门禁的已知可选引用（Gradle 底包 dex 同样缺失，运行时均有
# 守卫/仅注解）：OkHttp 平台 TLS 探测、Room paging 可选集成、
# Guava/Kotlin 注解。新增缺失一律构建失败，防 allowlist 误删运行时类。
KNOWN_OPTIONAL_MISSING_PREFIXES = (
    'Landroidx/paging/', 'Lorg/conscrypt/', 'Lorg/bouncycastle/jsse/',
    'Lorg/openjsse/', 'Lorg/checkerframework/', 'Lorg/jspecify/',
    'Lkotlin/annotations/jvm/', 'Lcom/google/errorprone/annotations/',
    'Lcom/google/j2objc/annotations/', 'Ljavax/annotation/',
)
_PLATFORM_PREFIXES = (
    'Landroid/', 'Ljava/', 'Ljavax/', 'Ldalvik/', 'Lcom/android/',
    'Lorg/apache/http/', 'Lorg/json/', 'Lorg/w3c/', 'Lorg/xml/',
    'Lorg/xmlpull/', 'Lsun/', 'Ljdk/',
)

def check_dex_missing_classes(dex_dir):
    """解析 d8 产物 dex 的 type_ids 与 class_defs：被引用但未定义、
    非平台、非已知可选的类型即缺类风险（NoClassDefFoundError），
    直接失败并点名。只读解析，不依赖 dexdump。"""
    defined, referenced = set(), set()
    for dex in sorted(pathlib.Path(dex_dir).glob('*.dex')):
        data = dex.read_bytes()
        if data[:4] != b'dex\n':
            raise SystemExit(f'dex 文件头不合法: {dex}')
        (string_size, string_off, type_size, type_off,
         _proto_size, _proto_off, _field_size, _field_off,
         _method_size, _method_off,
         class_size, class_off) = struct.unpack_from('<12I', data, 56)
        strings = []
        for i in range(string_size):
            off = struct.unpack_from('<I', data, string_off + 4 * i)[0]
            # uleb128 长度前缀
            while data[off] & 0x80:
                off += 1
            off += 1
            end = data.index(b'\x00', off)
            strings.append(data[off:end].decode('utf-8', 'replace'))
        types = [strings[struct.unpack_from(
            '<I', data, type_off + 4 * i)[0]] for i in range(type_size)]
        referenced.update(types)
        for i in range(class_size):
            idx = struct.unpack_from('<I', data, class_off + 32 * i)[0]
            defined.add(types[idx])
    missing = []
    for t in sorted(referenced):
        base = t.lstrip('[')
        if (not base.startswith('L') or base in defined
                or base.startswith(_PLATFORM_PREFIXES)
                or base.startswith(KNOWN_OPTIONAL_MISSING_PREFIXES)):
            continue
        missing.append(base)
    if missing:
        raise SystemExit(
            'dex 缺类门禁失败：以下类型被引用但未打包（allowlist '
            '误删或依赖未声明），拒绝出包：\n  '
            + '\n  '.join(missing[:50])
            + (f'\n  …共 {len(missing)} 个' if len(missing) > 50 else ''))
    print(f'dex 缺类门禁 ok: defined={len(defined)} '
          f'referenced={len(referenced)}')

# R.jar 中已移除库的 R 类（中间产物来自含 navigation/tooling 的旧
# 依赖集）：过滤后编译期引用会直接报错，而不是把悬空 R 类打进 dex
_STALE_R_PREFIXES = ('androidx/navigation/',
                     'androidx/compose/ui/tooling/')

def filtered_r_jar(r_jar, work):
    dest = work / 'R-filtered.jar'
    kept = dropped = 0
    with zipfile.ZipFile(r_jar) as zin, \
            zipfile.ZipFile(dest, 'w', zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            if item.filename.startswith(_STALE_R_PREFIXES):
                dropped += 1
                continue
            zout.writestr(item, zin.read(item.filename))
            kept += 1
    print(f'R.jar: kept={kept} dropped-stale={dropped}')
    return dest

def _find_one(pattern, what):
    found = sorted(CACHE.rglob(pattern))
    if not found:
        raise SystemExit(f'缓存中找不到{what}（{pattern}），先联网跑一次 Gradle 拉取')
    return found[0]

def main(argv=None):
    parser = argparse.ArgumentParser(description='悦影手动离线构建流水线')
    parser.add_argument('--allow-stale-res', action='store_true',
                        help='res 中间产物缺失时沿用底包资源（默认失败，S 批）')
    parser.add_argument('--allow-room-mismatch', action='store_true',
                        help='Room generated 与 room-impl/ 哈希不一致时放行（默认失败，S 批）')
    args = parser.parse_args(argv)
    vname, vcode = read_version()
    print(f'version: {vname} ({vcode})')
    # 源清单契约预检（S 批）：拼写错误构建前失败，不等真机
    r = subprocess.run([sys.executable, str(ROOT / 'tools/check_sources.py')])
    if r.returncode != 0:
        raise SystemExit('源清单契约校验失败，见上方 FAIL 行')
    if not BASE_APK.exists():
        raise SystemExit(f'底包 APK 缺失：{BASE_APK}，先跑一次 Gradle assembleDebug')
    if WORK.exists():
        shutil.rmtree(WORK)
    WORK.mkdir(parents=True)
    deps = collect_deps()
    print(f'deps: {len(deps)} jars')
    android_jar = SDK / 'platforms/android-35/android.jar'
    if not android_jar.exists():
        raise SystemExit(f'android.jar 缺失：{android_jar}')
    r_jar = ROOT / 'app/build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/processDebugResources/R.jar'
    if not r_jar.exists():
        raise SystemExit(f'R.jar 缺失：{r_jar}，先跑一次 Gradle assembleDebug')
    # 过滤已移除库（navigation/tooling）的悬空 R 类，编译与 d8 共用
    r_jar = filtered_r_jar(r_jar, WORK)
    # Room 生成源码：哈希校验后取一处（S 批 room_impl_sources），
    # 不再子串判断新旧、不静默用旧 DAO
    gen_src = room_impl_sources(allow_mismatch=args.allow_room_mismatch)
    sources = list((ROOT / 'app/src/main/java').rglob('*.kt')) + gen_src
    print(f'sources: {len(sources)} kt files')
    compiler = _find_one('kotlin-compiler-embeddable-2.0.21.jar', 'Kotlin 编译器')
    compose_plugin = _find_one(
        'kotlin-compose-compiler-plugin-embeddable-2.0.21.jar', 'Compose 编译器插件')
    classes_dir = WORK / 'classes'; classes_dir.mkdir()
    classpath = os.pathsep.join(str(p) for p in [android_jar, r_jar] + deps)
    stdlib = _find_one('kotlin-stdlib-2.0.21.jar', 'Kotlin 标准库')
    # 编译器 classpath 构件钉死版本：通配符按路径排序会选到缓存中
    # 旧版（coroutines-core-jvm-*.jar 曾选 1.6.4 而非运行时 1.9.0）
    extra = [_find_one('kotlinx-coroutines-core-jvm-1.9.0.jar', 'coroutines core'),
             _find_one('trove4j-1.0.20200330.jar', 'trove4j'),
             _find_one('annotations-13.0.jar', 'annotations')]
    compiler_cp = ':'.join(str(x) for x in [compiler, stdlib] + extra)
    run([JDK, '-Xmx768m', '-cp', compiler_cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
         '-classpath', classpath, '-d', classes_dir,
         '-jvm-target', '17', '-no-stdlib', '-no-reflect',
         f'-Xplugin={compose_plugin}',
         '-P', 'plugin:androidx.compose.compiler.plugins.kotlin:generateFunctionKeyMetaClasses=false',
         ] + sources)
    # d8: app classes + deps + 过滤后 R.jar（旧版 rglob 全部 R.jar，
    # 多个中间产物并存时会重复/影子 R 类）
    dex_dir = WORK / 'dex'; dex_dir.mkdir()
    class_files = list(classes_dir.rglob('*.class'))
    run([BT / 'd8', '--lib', android_jar, '--min-api', '26', '--output', dex_dir]
        + class_files + deps + [r_jar])
    # dex 缺类门禁：allowlist 误删运行时类在此失败，不等真机
    check_dex_missing_classes(dex_dir)
    # 组装 APK（隐患复查）：不再整包继承底包文件。旧版除 dex/assets/
    # res 外全抄底包，导致底包 META-INF/services 遮蔽 deps 合并结果、
    # 已移除库的 .version 残留、新增库的 jni/assets/版本文件静默缺失。
    # 现在底包只保留 app-metadata（及 --allow-stale-res 时的
    # manifest/res），其余全部由 allowlist 构件 + 源码重新生成。
    linked = link_resources(allow_stale_res=args.allow_stale_res)
    unsigned = WORK / 'unsigned.apk'
    written = set()

    def write_entry(zout, name, data, stored=False):
        if name in written:
            return
        written.add(name)
        if stored:
            info = zipfile.ZipInfo(name)
            info.compress_type = zipfile.ZIP_STORED
            zout.writestr(info, data)
        else:
            zout.writestr(name, data)

    with zipfile.ZipFile(BASE_APK) as zin, zipfile.ZipFile(unsigned, 'w', zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            name = item.filename
            keep = name == 'META-INF/com/android/build/gradle/app-metadata.properties'
            if not linked and (name in ('AndroidManifest.xml', 'resources.arsc')
                               or name.startswith('res/')):
                keep = True  # --allow-stale-res：沿用底包资源/manifest
            if not keep or name in written:
                continue
            written.add(name)
            data = zin.read(name)
            if name == 'AndroidManifest.xml':
                data = patch_manifest_pip(data)
            zout.writestr(item, data)
        if linked:
            with zipfile.ZipFile(linked) as zl:
                for item in zl.infolist():
                    if item.filename in written:
                        continue
                    written.add(item.filename)
                    data = zl.read(item.filename)
                    if item.filename == 'AndroidManifest.xml':
                        data = patch_manifest_pip(data)
                    zout.writestr(item, data)
        for dex in sorted(dex_dir.glob('*.dex')):
            zout.write(dex, dex.name)
            written.add(dex.name)
        # deps jar 资源 + services 合并：.version/kotlin_builtins/
        # publicsuffix 等运行时资源由当前构件生成（AGP 同口径排除
        # maven 元数据、proguard 规则、kotlin_module/metadata）
        services = {}
        for jar in deps:
            # 读取失败直接失败（S 批）：旧行为 except: pass
            # 会静默丢 ServiceLoader 注册，运行时才爆
            try:
                with zipfile.ZipFile(jar) as z:
                    for n in z.namelist():
                        if n.endswith('/') or n.endswith('.class'):
                            continue
                        if n.startswith('META-INF/services/'):
                            services.setdefault(n, set()).update(
                                l.strip() for l in z.read(n).decode(
                                    'utf-8', 'ignore').splitlines()
                                if l.strip()
                                and not l.strip().startswith('#'))
                            continue
                        if (n.startswith('META-INF/maven/')
                                or n.startswith('META-INF/proguard/')
                                or '/proguard/' in n or '/r8' in n
                                or n.endswith(('.kotlin_module',
                                               '.kotlin_metadata', '.pro'))
                                or n in ('META-INF/MANIFEST.MF',
                                         'META-INF/LICENSE')):
                            continue
                        write_entry(zout, n, z.read(n))
            except SystemExit:
                raise
            except Exception as e:
                raise SystemExit(f'读取依赖资源失败：{jar}：{e}')
        for n, lines in services.items():
            body = '\n'.join(sorted(lines)) + '\n'
            write_entry(zout, n, body)
        # allowlist AAR 的 jni .so（stored，extractNativeLibs=false
        # 直接 mmap，zipalign -p 页对齐）与 assets
        for _key, aar in sorted(allowlist_aars()):
            with zipfile.ZipFile(aar) as z:
                for n in z.namelist():
                    if n.startswith('jni/') and n.endswith('.so'):
                        write_entry(zout, 'lib/' + n[len('jni/'):],
                                    z.read(n), stored=True)
                    elif n.startswith('assets/') and not n.endswith('/'):
                        write_entry(zout, n, z.read(n))
        assets = ROOT / 'app/src/main/assets'
        for f in assets.rglob('*'):
            if f.is_file():
                name = 'assets/' + str(f.relative_to(assets))
                if name not in written:
                    written.add(name)
                    zout.write(f, name)
    aligned = WORK / 'aligned.apk'
    # -p：stored .so 页对齐（extractNativeLibs=false 直接 mmap）
    run([BT / 'zipalign', '-f', '-p', '4', unsigned, aligned])
    # 签名一致性（隐患复查）：keystore 缺失直接失败。旧版静默生成
    # 新 keystore，新证书签出的包无法覆盖安装旧版（签名不一致），
    # 且交付时无任何提示。正式签名迁移见 docs/SIGNING_AND_NAS.md，
    # 换证书时同步更新下方指纹钉子并告知用户需卸载重装。
    if not KEYSTORE.exists():
        raise SystemExit(
            f'签名 keystore 缺失：{KEYSTORE}，拒绝静默生成新证书'
            '（新证书无法覆盖安装已交付版本）；恢复原 keystore 后重试')
    run([BT / 'apksigner', 'sign', '--ks', KEYSTORE, '--ks-pass', 'pass:android',
         '--key-pass', 'pass:android', '--out', OUT_APK, aligned])
    verify = subprocess.run(
        [str(BT / 'apksigner'), 'verify', '--print-certs', str(OUT_APK)],
        env=ENV, capture_output=True, text=True)
    if verify.returncode != 0:
        raise SystemExit(f'apksigner verify 失败：{verify.stdout} {verify.stderr}')
    # 证书指纹钉死（自 v0.7.1 起全部手动包同一证书，覆盖升级前提）
    expected_cert = ('08901925be51847e59aa0c522caf9b16c91ec4e817d0fb'
                     'afcbd50e6700ea3c37')
    m = re.search(r'certificate SHA-256 digest: ([0-9a-f]+)', verify.stdout)
    if not m or m.group(1) != expected_cert:
        raise SystemExit(
            f'签名证书指纹不一致：实际 {m.group(1) if m else "未知"}，'
            f'预期 {expected_cert}，拒绝交付无法覆盖安装的包')
    print('APK:', OUT_APK, OUT_APK.stat().st_size // 1024, 'KB', f'v{vname} ({vcode})')

if __name__ == '__main__':
    main()
