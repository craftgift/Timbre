#!/usr/bin/env python3
"""python scripts/pack_jdr.py samples/demo-source demo.jdr"""
import json
import re
import sys
import tempfile
import zipfile
from pathlib import Path

# Keep these limits and field rules in sync with JdrArchive.kt.
MIB = 1024 * 1024
MAX_FILE = 5 * MIB
MAX_TOTAL = 32 * MIB
MAX_ZIP = 20 * MIB
MAX_ENTRIES = 64
CAPABILITIES = {'search', 'chapters', 'audio', 'login', 'subtitles', 'chapterPaging'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def text(obj, key, optional=False):
    value = obj.get(key, '')
    require(isinstance(value, str) and (optional or value.strip()), f'{key} 必须是字符串且必填项不能为空')
    return value


def objects(obj, key):
    items = obj.get(key, [])
    require(isinstance(items, list) and all(isinstance(x, dict) for x in items), f'{key} 必须是对象数组')
    return items


def integer(obj, key, low, high):
    if key in obj:
        n = obj[key]
        require(type(n) is int and low <= n <= high, f'{key} 必须是 {low} 到 {high} 的整数')


def check_meta(obj, seen, label):
    sid = text(obj, 'id')
    require(re.fullmatch(r'[a-z0-9][a-z0-9_-]{0,63}', sid), f'{label} id 非法: {sid}')
    require(sid not in seen, f'{label} id 重复: {sid}')
    seen.add(sid)
    text(obj, 'name')
    description = text(obj, 'description', optional=True)
    require(len(description.encode('utf-16-le')) <= 400, f'{label} {sid} 的说明超过 200 字')
    return sid


class Package:
    def __init__(self, src, output):
        self.root = src.resolve(strict=True)
        self.output = output.resolve()
        self.files = {}
        self.total = 0

    def read(self, name):
        if name in self.files:
            return self.files[name].decode('utf-8')
        require(len(self.files) < MAX_ENTRIES, '包内文件数超过 64')
        require(name and not any(c in name for c in ('..', '\\', ':', '\x00'))
                and all(part not in ('', '.') for part in name.split('/')), f'非法包内路径: {name}')
        path = (self.root / name).resolve()
        require(path.is_relative_to(self.root) and path.is_file(), f'文件不存在或超出源目录: {name}')
        require(path != self.output, f'输出不能覆盖输入文件: {name}')
        with path.open('rb') as stream:
            data = stream.read(MAX_FILE + 1)
        require(len(data) <= MAX_FILE, f'文件超过 5 MiB: {name}')
        self.total += len(data)
        require(self.total <= MAX_TOTAL, '解压总量超过 32 MiB')
        self.files[name] = data
        return data.decode('utf-8')

    def config(self, name):
        try:
            obj = json.loads(self.read(name))
        except json.JSONDecodeError as error:
            raise ValueError(f'{name}: {error}') from error
        require(isinstance(obj, dict), f'{name} 必须是 JSON 对象')
        return obj

    def script(self, name):
        require(name != 'manifest.json', 'manifest.json 不能作为脚本')
        body = self.read(name)
        require(body.strip(), f'脚本文件为空: {name}')
        return body

    def recommenders(self, source):
        slots = objects(source, 'recommenders')
        config_name = text(source, 'recommenderConfig', optional=True)
        default = ''
        if config_name.strip():
            # The host deserializes inline entries before replacing them.
            for slot in slots:
                for key in ('id', 'name', 'entry'):
                    require(isinstance(slot.get(key), str), f'内联推荐位缺少有效的 {key}')
                for key in ('script', 'description'):
                    text(slot, key, optional=True)
                for key in ('pageSize', 'cacheMinutes'):
                    integer(slot, key, -(2**31), 2**31 - 1)
            require(config_name != 'manifest.json', '推荐配置不可引用 manifest.json')
            config = self.config(config_name)
            slots = objects(config, 'recommenders')
            require(slots, f'推荐配置为空: {config_name}')
            default = text(config, 'script', optional=True)
        seen = set()
        for slot in slots:
            sid = check_meta(slot, seen, '推荐位')
            entry = text(slot, 'entry')
            require(re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*', entry), f'推荐位 {sid} 的 entry 非法')
            integer(slot, 'cacheMinutes', 0, 10080)
            integer(slot, 'pageSize', -1, 100)
            script = text(slot, 'script', optional=True)
            if not script.strip():
                script = default
            require(script.strip(), f'推荐位 {sid} 缺少 script')
            if entry not in self.script(script):
                print(f'  ! {script}: 未静态识别入口 {entry}，请在 App 中验证')

    def collect(self):
        manifest = self.config('manifest.json')
        require(re.fullmatch(r'[a-z0-9][a-z0-9._-]{1,63}', text(manifest, 'id')), 'manifest.id 非法')
        text(manifest, 'name')
        text(manifest, 'version')
        for key in ('author', 'description', 'homepage'):
            text(manifest, key, optional=True)
        require(isinstance(manifest.get('allowInsecure', False), bool), 'allowInsecure 必须是布尔值')
        sources = objects(manifest, 'sources')
        require(sources, 'manifest.sources 不能为空')
        seen = set()
        for source in sources:
            sid = check_meta(source, seen, '源')
            caps = source.get('capabilities', [])
            require(isinstance(caps, list), f'源 {sid} 的 capabilities 必须是数组')
            for cap in caps:
                require(isinstance(cap, str) and cap in CAPABILITIES, f'源 {sid} 含未知能力: {cap}')
            options = source.get('chapterPagingOptions')
            if options is not None:
                require(isinstance(options, dict), f'源 {sid} 的 chapterPagingOptions 必须是对象')
                integer(options, 'pageSize', 1, 100)
                integer(options, 'prefetchDistance', 0, 100)
            name = text(source, 'script')
            registered = re.search(r'''\bregisterSource\s*\(\s*\{\s*['"]?id['"]?\s*:\s*(['"])([^'"]*)\1\s*[,}]''', self.script(name))
            if registered:
                require(registered[2] == sid, f'{name} 注册 id {registered[2]} 与 manifest 的 {sid} 不一致')
            else:
                print(f'  ! {name}: 未静态识别 registerSource id，请在 App 中验证')
            self.recommenders(source)


def pack(src: Path, output: Path):
    package = Package(src, output)
    package.collect()
    # Same filesystem, so replacement is atomic even when repacking in place.
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        archive = Path(tmp) / 'package.jdr'
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED) as z:
            for name, data in package.files.items():
                z.writestr(name, data)
        require(archive.stat().st_size <= MAX_ZIP, '压缩包超过 20 MiB')
        archive.replace(output)


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit('用法: python pack_jdr.py <目录> <输出.jdr>')
    try:
        out = Path(sys.argv[2])
        pack(Path(sys.argv[1]), out)
        print(f'已生成 {out.resolve()} ({out.stat().st_size} bytes)')
    except (OSError, ValueError) as error:
        sys.exit(f'打包失败: {error}')
