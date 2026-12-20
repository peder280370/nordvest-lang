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

/**
 * The `nv` to use: the one in the settings; else the build of a workspace folder that is the
 * Nordvest repository, so that work on the compiler is seen at once; else the JAR that came
 * with the extension; else whatever `nv` is on the PATH.
 */
export function toolchain(context: vscode.ExtensionContext): Toolchain {
    const set = vscode.workspace.getConfiguration('nordvest').get<string>('path', '').trim();
    if (set) return { command: set, args: [] };
    const jars = (vscode.workspace.workspaceFolders ?? []).map(f => path.join(f.uri.fsPath, 'tools', 'build', 'libs', 'nv.jar'));
    jars.push(context.asAbsolutePath(path.join('server', 'nv.jar')));
    const jar = jars.find(j => fs.existsSync(j));
    if (jar) return { command: java(), args: ['-jar', jar] };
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
