#!/usr/bin/env python3
"""Static validation of a source directory or existing .jdr, without extracting it."""
import sys
import tempfile
import zipfile
from pathlib import Path

from pack_jdr import MAX_ENTRIES, MAX_FILE, MAX_TOTAL, MAX_ZIP, Package, pack, require


class Archive(Package):
    def __init__(self, archive):
        self.files = {}
        entries = archive.infolist()
        require(len(entries) <= MAX_ENTRIES, '包内文件数超过 64')
        total = 0
        for entry in entries:
            name = entry.filename
            require(not name.startswith('/') and '..' not in name and '\\' not in name,
                    f'非法包内路径: {name}')
            require(name not in self.files, f'包内文件重复: {name}')
            require(entry.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
                    f'不支持的压缩方式: {name}')
            require(entry.file_size <= MAX_FILE, f'文件超过 5 MiB: {name}')
            total += entry.file_size
            require(total <= MAX_TOTAL, '解压总量超过 32 MiB')
            if entry.is_dir():
                require(entry.file_size == 0, f'目录条目不能包含数据: {name}')
            else:
                self.files[name] = archive.read(entry)
                if name.lower().endswith('.jdr'):
                    print(f'  ! 包中包含其他接口包: {name}')

    def read(self, name):
        require(name in self.files, f'包内缺少文件: {name}')
        return self.files[name].decode('utf-8')


def validate(path):
    if path.is_dir():
        with tempfile.TemporaryDirectory() as tmp:
            pack(path, Path(tmp) / 'test.jdr')
    else:
        require(path.stat().st_size <= MAX_ZIP, '压缩包超过 20 MiB')
        with zipfile.ZipFile(path) as archive:
            Archive(archive).collect()


if __name__ == '__main__':
    if len(sys.argv) != 2:
        sys.exit('用法: python validate_jdr.py <源目录或 .jdr>')
    try:
        validate(Path(sys.argv[1]))
        print('静态校验通过，实际运行请在 App 中验证')
    except (OSError, ValueError, RuntimeError, zipfile.BadZipFile) as error:
        sys.exit(f'校验失败: {error}')
