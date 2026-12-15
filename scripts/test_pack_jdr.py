import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from pack_jdr import pack
from validate_jdr import validate


class PackageTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.output = self.root / 'test.jdr'
        self.manifest = self.root / 'manifest.json'
        self.script = self.root / 'main.js'
        self.script.write_text('registerSource({"id": "x"})', encoding='utf8')
        self.source = dict(id='x', name='X', script='main.js')

    def build(self, *sources):
        manifest = dict(id='ab', name='Demo', version='1', sources=sources)
        self.manifest.write_text(json.dumps(manifest), encoding='utf8')
        pack(self.root, self.output)

    def test_invalid_sources(self):
        for sources in [[], [self.source] * 2, *[[dict(self.source, **change)] for change in [
            dict(capabilities=['wrong']), dict(chapterPagingOptions={'pageSize': 101}),
            dict(chapterPagingOptions={'pageSize': True}), dict(chapterPagingOptions={'prefetchDistance': -1}),
            dict(script='none.js'), dict(script='../main.js'), dict(name=' '), dict(id='other'),
            dict(description='🎵' * 101), dict(recommenders=[dict(id='a', entry='f', name='A')]),
        ]]]:
            with self.subTest(sources=sources), self.assertRaises(ValueError):
                self.build(*sources)
            self.assertFalse(self.output.exists())

    def test_repack_and_preserve_last_good(self):
        for name in ('old.jdr', 'test.cjs', 'README.md'):
            (self.root / name).touch()
        for _ in range(2):
            self.build(self.source)
            validate(self.output)
            with zipfile.ZipFile(self.output) as z:
                self.assertEqual(set(z.namelist()), {'manifest.json', 'main.js'})
        original = self.output.read_bytes()
        self.script.write_text('  ')
        with self.assertRaises(ValueError):
            self.build(self.source)
        self.assertEqual(original, self.output.read_bytes())

    def test_external_replaces_inline_and_inherits(self):
        slot = dict(id='hot', name='Hot', entry='hot', pageSize=-1, cacheMinutes=10080)
        source = dict(self.source, recommenderConfig='rank.json', recommenders=[dict(slot, script='unused.js')])
        (self.root / 'rank.js').write_text('function hot() {}')
        config = self.root / 'rank.json'
        for slots in ([], [slot, slot], [dict(slot, entry='1hot')], [dict(slot, cacheMinutes=10081)]):
            config.write_text(json.dumps(dict(script='rank.js', recommenders=slots)))
            with self.assertRaises(ValueError):
                self.build(source)
        config.write_text(json.dumps(dict(script='rank.js', recommenders=[slot])))
        self.build(source)
        validate(self.output)
        with zipfile.ZipFile(self.output) as z:
            self.assertEqual(set(z.namelist()), {'manifest.json', 'main.js', 'rank.js', 'rank.json'})

    def test_limits_and_output_collision(self):
        for limit in ('MAX_ENTRIES', 'MAX_TOTAL', 'MAX_FILE', 'MAX_ZIP'):
            with patch('pack_jdr.' + limit, 1), self.assertRaises(ValueError):
                self.build(self.source)
            self.assertFalse(self.output.exists())
        with self.assertRaises(ValueError):
            pack(self.root, self.script)

    def test_missing_archive_entry(self):
        self.build(self.source)
        with zipfile.ZipFile(self.output, 'w') as z:
            z.write(self.manifest, 'manifest.json')
        with self.assertRaises(ValueError):
            validate(self.output)


if __name__ == '__main__':
    unittest.main()
