"""Architectural checks that also run without Gradle or Docker."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]


class SdkBoundaries(unittest.TestCase):
    def test_api(self):
        for lib, expected in {
            'invocation-api': {'InvocationRequest', 'ErrorInfo', 'ResponseHeaderPolicy'},
            'handler-api': {'FunctionHandler', 'HandlerResponse'},
        }.items():
            root = ROOT / 'libraries/java' / lib
            sources = list((root / 'src/main').rglob('*.java'))
            self.assertEqual({p.stem for p in sources}, expected)
            text = (root / 'build.gradle').read_text() + ''.join(p.read_text() for p in sources)
            for forbidden in ('spring', 'logback', 'FunctionSpec', 'RawJson', ':common'):
                self.assertNotIn(forbidden, text)

    def test_sdk(self):
        for sdk in ('java', 'java-lite'):
            root = ROOT / 'sdks' / sdk
            build = (root / 'build.gradle').read_text()
            for project in (':common', ':control-plane', ':execution-runtime'):
                self.assertNotIn(project, build)
            self.assertIn(':handler-api', build)
            for file in (root / 'src').rglob('*.java'):
                self.assertNotIn('nanofaas.controlplane.', file.read_text(), str(file))

    def test_lite_images(self):
        for name in ('word-stats-lite', 'json-transform-lite', 'roman-numeral-lite'):
            root = ROOT / 'functions/java' / name
            for file in ('Dockerfile', 'settings.gradle.docker'):
                text = (root / file).read_text()
                self.assertNotIn('common', text)
                for lib in ('invocation-api', 'handler-api', 'logging-runtime'):
                    self.assertIn(lib, text)
