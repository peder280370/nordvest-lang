// Runs the extension in a real Visual Studio Code (downloaded to .vscode-test/ the first time),
// with the repository as the workspace, so the language server is the build in tools/build/libs.
import { runTests } from '@vscode/test-electron';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
try {
    await runTests({
        extensionDevelopmentPath: resolve(here, '../..'),
        extensionTestsPath: resolve(here, 'suite.cjs'),
        launchArgs: [resolve(here, '../../../..'), '--disable-extensions', '--disable-workspace-trust'],
    });
} catch (e) {
    console.error(e);
    process.exit(1);
}
