import * as fs from 'node:fs';
import * as path from 'node:path';
import * as vscode from 'vscode';

/** How to run `nv`: a command and the arguments that come before `run`, `lsp` and the rest. */
export interface Toolchain {
    command: string;
    args: string[];
}

function java(): string {
    const set = vscode.workspace.getConfiguration('nordvest').get<string>('javaPath', '').trim();
    if (set) return set;
    const home = process.env.JAVA_HOME;
    if (home) {
        const found = path.join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
        if (fs.existsSync(found)) return found;
    }
    return 'java';
}

/** The `nv` on the PATH, if there is one: an installed toolchain. */
function installed(): string | undefined {
    const names = process.platform === 'win32' ? ['nv.cmd', 'nv.exe'] : ['nv'];
    for (const dir of (process.env.PATH ?? '').split(path.delimiter)) {
        if (!dir) continue;
        for (const name of names) {
            const found = path.join(dir, name);
            try { if (fs.statSync(found).isFile()) return found; } catch { /* not there */ }
        }
    }
    return undefined;
}

/**
 * The `nv` to use: the one in the settings; else the build of a workspace folder that is the
 * Nordvest repository, so that work on the compiler is seen at once; else the `nv` on the PATH,
 * so that the editor and the terminal are one compiler and say the same of a program; else the
 * JAR that came with the extension.
 */
export function toolchain(context: vscode.ExtensionContext): Toolchain {
    const set = vscode.workspace.getConfiguration('nordvest').get<string>('path', '').trim();
    if (set) return { command: set, args: [] };
    const built = (vscode.workspace.workspaceFolders ?? []).map(f => path.join(f.uri.fsPath, 'tools', 'build', 'libs', 'nv.jar')).find(j => fs.existsSync(j));
    if (built) return { command: java(), args: ['-jar', built] };
    const onPath = installed();
    if (onPath) return { command: onPath, args: [] };
    const own = context.asAbsolutePath(path.join('server', 'nv.jar'));
    if (fs.existsSync(own)) return { command: java(), args: ['-jar', own] };
    return { command: 'nv', args: [] };
}

/** The Nordvest file to run, saved: the one with this URI, or the one in the editor. Nothing, with a message saying why, when there is none. */
export async function fileToRun(uri?: string): Promise<vscode.TextDocument | undefined> {
    const document = uri ? await vscode.workspace.openTextDocument(vscode.Uri.parse(uri)) : vscode.window.activeTextEditor?.document;
    if (!document || document.languageId !== 'nordvest' || document.uri.scheme !== 'file') {
        vscode.window.showInformationMessage('Nordvest: open a .nv file first.');
        return undefined;
    }
    if (document.isDirty && !(await document.save())) return undefined;
    return document;
}
