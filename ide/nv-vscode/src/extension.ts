import * as path from 'node:path';
import * as vscode from 'vscode';
import { LanguageClient, LanguageClientOptions, ServerOptions } from 'vscode-languageclient/node';
import { registerDebugger } from './debugger';
import { fileToRun, toolchain } from './toolchain';

/**
 * Nordvest in Visual Studio Code. Everything that needs to understand a program is asked of
 * `nv lsp`, which is the compiler: errors, hover, definition, references, completion, formatting,
 * quick fixes, the outline, and the colours. This file starts that server and runs programs;
 * `debugger.ts` debugs them.
 */

let client: LanguageClient | undefined;
let output: vscode.LogOutputChannel;

async function start(context: vscode.ExtensionContext): Promise<void> {
    const nv = toolchain(context);
    const server: ServerOptions = { command: nv.command, args: [...nv.args, 'lsp'] };
    const options: LanguageClientOptions = {
        documentSelector: [{ scheme: 'file', language: 'nordvest' }],
        outputChannel: output,
        // The server offers Run and Debug above `fn main` only to an editor that says it has the commands.
        initializationOptions: {
            runCommands: true,
            spellingHints: vscode.workspace.getConfiguration('nordvest').get<boolean>('hints.asciiSpellings', true),
        },
    };
    output.info(`Starting ${[nv.command, ...nv.args, 'lsp'].join(' ')}`);
    client = new LanguageClient('nordvest', 'Nordvest', server, options);
    try {
        await client.start();
    } catch (e) {
        client = undefined;
        const settings = 'Open Settings';
        const chosen = await vscode.window.showErrorMessage(
            `Nordvest: the language server did not start (${nv.command}: ${e instanceof Error ? e.message : e}). ` +
            'It needs nv, or nv.jar and Java 25 or later.', settings);
        if (chosen === settings) await vscode.commands.executeCommand('workbench.action.openSettings', 'nordvest.');
    }
}

async function stop(): Promise<void> {
    const old = client;
    client = undefined;
    try { await old?.stop(); } catch { /* It was not running. */ }
}

/** Runs `nv <verb> <the file in the editor>` in a terminal panel, after saving it. */
async function runFile(context: vscode.ExtensionContext, verb: 'run' | 'test', uri?: string): Promise<void> {
    const document = await fileToRun(uri);
    if (!document) return;
    const file = document.uri.fsPath;
    const folder = vscode.workspace.getWorkspaceFolder(document.uri);
    const nv = toolchain(context);
    const task = new vscode.Task(
        { type: 'process' }, folder ?? vscode.TaskScope.Workspace, `${verb} ${path.basename(file)}`, 'nv',
        new vscode.ProcessExecution(nv.command, [...nv.args, verb, file], { cwd: folder?.uri.fsPath ?? path.dirname(file) }));
    task.presentationOptions = { reveal: vscode.TaskRevealKind.Always, panel: vscode.TaskPanelKind.Dedicated, clear: true, focus: verb === 'run' };
    await vscode.tasks.executeTask(task);
}

/** Debugs the file in the editor: what F5 does when there is no launch.json. */
async function debugFile(uri?: string): Promise<void> {
    const document = await fileToRun(uri);
    if (!document) return;
    const file = document.uri.fsPath;
    await vscode.debug.startDebugging(vscode.workspace.getWorkspaceFolder(document.uri), { type: 'nordvest', request: 'launch', name: `Debug ${path.basename(file)}`, program: file });
}

export async function activate(context: vscode.ExtensionContext): Promise<void> {
    output = vscode.window.createOutputChannel('Nordvest', { log: true });
    context.subscriptions.push(
        output,
        // From the palette and the buttons above the editor these have no argument; from a button above
        // `fn main` or a test, which the language server puts there, the URI of the file.
        vscode.commands.registerCommand('nordvest.run', (uri?: unknown) => runFile(context, 'run', typeof uri === 'string' ? uri : undefined)),
        vscode.commands.registerCommand('nordvest.test', (uri?: unknown) => runFile(context, 'test', typeof uri === 'string' ? uri : undefined)),
        vscode.commands.registerCommand('nordvest.debug', (uri?: unknown) => debugFile(typeof uri === 'string' ? uri : undefined)),
        vscode.commands.registerCommand('nordvest.restartServer', async () => { await stop(); await start(context); }),
        vscode.workspace.onDidChangeConfiguration(async e => {
            if (['nordvest.path', 'nordvest.javaPath', 'nordvest.hints.asciiSpellings'].some(s => e.affectsConfiguration(s))) { await stop(); await start(context); }
        }),
    );
    registerDebugger(context, output);
    await start(context);
}

export async function deactivate(): Promise<void> {
    await stop();
}
