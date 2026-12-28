#!/usr/bin/env python3
"""Build and run small Maven and Gradle projects that install the SDK exactly as the README says.

The repository is a local copy of the one we publish, given with --site.
"""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import os
import re
import subprocess
import tempfile
import threading

ROOT = Path(__file__).resolve().parents[1]
PUBLIC = 'https://maven.trustedrouter.com'
SOURCE = '''
import com.trustedrouter.TrustedRouterClient;
import com.trustedrouter.TrustedRouterOptions;
import com.trustedrouter.requests.ChatRequest;
public final class Consumer {
    public static void main(String[] args) throws Exception {
        try (TrustedRouterClient client = new TrustedRouterClient(TrustedRouterOptions.builder()
                .apiKey("consumer-test-key").baseUrl(args[0]).controlBaseUrl(args[0])
                .maxRetries(0).telemetry(Boolean.FALSE).build())) {
            System.out.println("CONSUMER_OK " + client.chatCompletions(ChatRequest.builder()
                    .model("fake-model").message("user", "ping").build()).firstText());
        }
    }
}
'''


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers['Content-Length']))
        body = b'{"id":"consumer","choices":[{"message":{"role":"assistant","content":"PONG"}}]}'
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def readme_snippets(language, site, version):
    """The README's install snippets, with the local repository and the version just built."""
    readme = (ROOT / 'README.md').read_text(encoding='utf-8')
    install = readme[readme.index('## Install\n'):readme.index('## Java quickstart\n')]
    code = re.findall(rf'^```{language}\n(.*?)^```$', install, re.M | re.S)
    text = '\n'.join(snippet for snippet in code if not snippet.startswith('dependencyResolutionManagement'))
    assert text.count(PUBLIC) == 1, f'The {language} snippets must name {PUBLIC} once'
    text = text.replace(PUBLIC, site.resolve().as_uri())
    return re.sub(r'(trusted-router(?::|</artifactId>\s*<version>))[0-9.]+', r'\g<1>' + version, text)


def maven(work, site, version):
    snippets = readme_snippets('xml', site, version)
    repository, dependencies = re.fullmatch(
        r'(<repository>.*</repository>)\s*(<dependency>.*</dependency>)\s*', snippets, re.S).groups()
    (work / 'pom.xml').write_text(f'''<project xmlns="http://maven.apache.org/POM/4.0.0">
<modelVersion>4.0.0</modelVersion>
<groupId>example</groupId><artifactId>consumer</artifactId><version>1</version>
<properties>
  <maven.compiler.release>17</maven.compiler.release>
  <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
</properties>
<repositories>{repository}</repositories>
<dependencies>{dependencies}</dependencies>
</project>
''', encoding='utf-8')
    # A local repository of its own, so that nothing installed on this machine can help.
    subprocess.run(['mvn', '--batch-mode', '--no-transfer-progress', f'-Dmaven.repo.local={work / "m2"}',
                    'compile', 'org.apache.maven.plugins:maven-dependency-plugin:3.8.1:build-classpath',
                    '-Dmdep.outputFile=classpath.txt'], cwd=work, check=True, timeout=300)
    return [str(work / 'target/classes'), (work / 'classpath.txt').read_text().strip()]


def gradle(work, site, version):
    (work / 'settings.gradle.kts').write_text('rootProject.name = "consumer"\n', encoding='utf-8')
    (work / 'build.gradle.kts').write_text(
        'plugins { java }\n' + readme_snippets('kotlin', site, version) + '''
tasks.register("writeClasspath") {
    val classpath = sourceSets.main.get().runtimeClasspath
    inputs.files(classpath)
    doLast { file("classpath.txt").writeText(classpath.asPath) }
}
''', encoding='utf-8')
    subprocess.run([str(ROOT / 'gradlew'), '--project-dir', str(work), '--console=plain', 'writeClasspath'],
                   cwd=ROOT, check=True, timeout=300)
    return [(work / 'classpath.txt').read_text().strip()]


def run(tool, site, version):
    with tempfile.TemporaryDirectory(prefix='trusted-router-install-') as temporary:
        work = Path(temporary).resolve()
        source = work / 'src/main/java/Consumer.java'
        source.parent.mkdir(parents=True)
        source.write_text(SOURCE, encoding='utf-8')
        classpath = os.pathsep.join(tool(work, site, version))
        java = Path(os.environ['JAVA_HOME'], 'bin/java') if 'JAVA_HOME' in os.environ else 'java'
        with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                result = subprocess.run(
                    [str(java), '-cp', classpath, 'Consumer', f'http://127.0.0.1:{server.server_port}/v1'],
                    capture_output=True, text=True, timeout=60)
            finally:
                server.shutdown()
    print(result.stdout + result.stderr, flush=True)
    if result.returncode or 'CONSUMER_OK PONG' not in result.stdout:
        raise SystemExit(f'A {tool.__name__} project that follows the README does not work')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('tool', choices=['maven', 'gradle'])
    parser.add_argument('--site', type=Path, required=True)
    parser.add_argument('--version', required=True)
    args = parser.parse_args()
    run({'maven': maven, 'gradle': gradle}[args.tool], args.site, args.version)


if __name__ == '__main__':
    main()
