import { ChildProcess, execFile, execFileSync, spawn } from 'node:child_process';
import * as fs from 'node:fs';
import * as os from 'node:os';
import * as path from 'node:path';
import { promisify } from 'node:util';
import * as vscode from 'vscode';
import { toolchain } from './toolchain';

/**
 * Debugging: the program is built with `nv build -g` and run under `lldb-dap`, which speaks the
 * protocol the editor speaks. lldb shows Nordvest values through the script `nv debug --script`
 * names (`nv_lldb.py`). Between the editor and `lldb-dap` sits [LldbDap], which changes the
 * little that is lldb's and not the language's.
 */

/** The runtime function every panic goes through. */
const PANIC = 'nv_panic_c';

/** A value as lldb gives it, without the address it puts in front of a reference: `0x… [1, 2, 3]` is `[1, 2, 3]`. */
export function shown(value: string): string {
    return /^0x[0-9a-fA-F]+\s+(\S[\s\S]*)$/.exec(value)?.[1] ?? value;
}

interface Message {
    seq: number;
    type: 'request' | 'response' | 'event';
    [key: string]: any;
}

/**
 * `lldb-dap` as the editor's debug adapter, with three changes to what it says: a value is
 * shown without its address; a stop at a panic says so, with the panic's message; and the stack
 * of a thread stopped at a panic begins at the program's own frame, without the runtime's frames
 * above it. The editor opens on the top frame of a stack, whatever it is, so this is what puts
 * it on the line that panicked. The requests this class makes of its own stay out of the editor's sight.
 */
class LldbDap implements vscode.DebugAdapter {
    private readonly sent = new vscode.EventEmitter<vscode.DebugProtocolMessage>();
    readonly onDidSendMessage = this.sent.event;
    private readonly child: ChildProcess;
    private buffer = Buffer.alloc(0);
    /** Requests of this class's own, by their number: far above any the editor will reach. */
    private readonly own = new Map<number, (response: Message) => void>();
    private next = 1_000_000_000;
    /** For a thread stopped at a panic, how many frames of the runtime lie above the program's. */
    private readonly hidden = new Map<number, number>();
    /** The requests for a stack that were moved down past those frames, by their number. */
    private readonly moved = new Map<number, number>();
    /** What the adapter says is passed on in the order it was said, though some of it waits for an answer first. */
    private order: Promise<void> = Promise.resolve();

    constructor(adapter: string, private readonly log: vscode.LogOutputChannel) {
        this.child = spawn(adapter, [], { stdio: ['pipe', 'pipe', 'pipe'] });
        this.child.stdout!.on('data', (data: Buffer) => this.read(data));
        this.child.stderr!.on('data', (data: Buffer) => log.warn(`lldb-dap: ${data.toString().trimEnd()}`));
        this.child.on('error', e => {
            log.error(`lldb-dap could not be started: ${e.message}`);
            this.sent.fire({ seq: 0, type: 'event', event: 'terminated' } as vscode.DebugProtocolMessage);
        });
        this.child.on('exit', () => this.sent.fire({ seq: 0, type: 'event', event: 'terminated' } as vscode.DebugProtocolMessage));
    }

    handleMessage(message: vscode.DebugProtocolMessage): void {
        const request = message as Message;
        if (request.command === 'stackTrace') {
            const above = this.hidden.get(request.arguments?.threadId) ?? 0;
            if (above > 0) {
                request.arguments.startFrame = (request.arguments.startFrame ?? 0) + above;
                this.moved.set(request.seq, above);
            }
        } else if (['continue', 'next', 'stepIn', 'stepOut', 'stepBack', 'reverseContinue', 'goto', 'restartFrame'].includes(request.command)) {
            this.hidden.clear();
        }
        this.write(request);
    }

    dispose(): void {
        this.child.kill();
        this.sent.dispose();
    }

    private write(message: Message): void {
        const json = JSON.stringify(message);
        if (this.child.stdin!.writable) this.child.stdin!.write(`Content-Length: ${Buffer.byteLength(json)}\r\n\r\n${json}`);
    }

    private read(data: Buffer): void {
        this.buffer = Buffer.concat([this.buffer, data]);
        for (;;) {
            const end = this.buffer.indexOf('\r\n\r\n');
            if (end < 0) return;
            const length = Number(/Content-Length: (\d+)/i.exec(this.buffer.subarray(0, end).toString())?.[1] ?? 0);
            if (this.buffer.length < end + 4 + length) return;
            const message = JSON.parse(this.buffer.subarray(end + 4, end + 4 + length).toString()) as Message;
            this.buffer = this.buffer.subarray(end + 4 + length);
            // An answer to this class is taken at once: something in the queue is waiting for it.
            const mine = message.type === 'response' ? this.own.get(message.request_seq) : undefined;
            if (mine) { this.own.delete(message.request_seq); mine(message); continue; }
            this.order = this.order.then(() => this.pass(message)).catch(e => this.log.error(String(e)));
        }
    }

    private ask(command: string, args: object): Promise<Message> {
        return new Promise((resolve, reject) => {
            const seq = this.next++;
            const timer = setTimeout(() => { this.own.delete(seq); reject(new Error(`lldb-dap did not answer ${command}`)); }, 5000);
            this.own.set(seq, response => { clearTimeout(timer); resolve(response); });
            this.write({ seq, type: 'request', command, arguments: args });
        });
    }

    /** The program is running: what lldb-dap says from here on is shown. */
    private started = false;

    private async pass(message: Message): Promise<void> {
        if (message.type === 'response' && message.command === 'stackTrace') {
            const above = this.moved.get(message.request_seq) ?? 0;
            this.moved.delete(message.request_seq);
            if (above > 0 && typeof message.body?.totalFrames === 'number') message.body.totalFrames = Math.max(0, message.body.totalFrames - above);
        }
        if (message.type === 'event' && message.event === 'continued') this.hidden.clear();
        // Before the program starts, lldb-dap echoes the commands that set it up (the script it loads, the
        // breakpoint for panics). They are this extension's doing and not the program's, so only an error is shown.
        if (message.type === 'event' && message.event === 'process') this.started = true;
        if (message.type === 'event' && message.event === 'output' && !this.started && (message.body?.category ?? 'console') === 'console'
            && !/error/i.test(message.body?.output ?? '')) return;
        if (message.type === 'response' && message.success && message.body) {
            if (message.command === 'variables') for (const v of message.body.variables ?? []) v.value = shown(v.value ?? '');
            if (message.command === 'evaluate' && typeof message.body.result === 'string') message.body.result = shown(message.body.result);
            if (message.command === 'setVariable' && typeof message.body.value === 'string') message.body.value = shown(message.body.value);
        }
        if (message.type === 'event' && message.event === 'stopped' && message.body?.reason === 'breakpoint') {
            const panic = await this.panic(message.body.threadId).catch(() => undefined);
            if (panic !== undefined) {
                const text = panic ? `panic: ${panic}` : 'panic';
                message.body.description = `Paused on a ${text}`;
                delete message.body.hitBreakpointIds;
                this.sent.fire({ seq: 0, type: 'event', event: 'output', body: { category: 'important', output: `Stopped at a ${text}\n` } } as vscode.DebugProtocolMessage);
            }
        }
        this.sent.fire(message as vscode.DebugProtocolMessage);
    }

    /** The message of the panic the thread has stopped at, or undefined when it has stopped somewhere else. */
    private async panic(thread: number): Promise<string | undefined> {
        const frames: any[] = (await this.ask('stackTrace', { threadId: thread, startFrame: 0, levels: 64 })).body?.stackFrames ?? [];
        const top = frames[0];
        if (top?.name !== PANIC) return undefined;
        // The program's frame is the first that has a file to show: the runtime's have none.
        const own = frames.findIndex(f => f.source?.path && !f.source.sourceReference && f.source.presentationHint !== 'deemphasize');
        if (own > 0) this.hidden.set(thread, own);
        const message = await this.ask('evaluate', { expression: '(const char *)$arg1', frameId: top.id, context: 'watch' }).catch(() => undefined);
        const text = shown(message?.body?.result ?? '');
        return text.startsWith('"') && text.endsWith('"') ? text.slice(1, -1) : text;
    }
}

let found: string | undefined;

/** `lldb-dap`: the one in the settings, else where Xcode, Homebrew or a Linux package puts it. */
function lldbDap(): string | undefined {
    const usable = (p: string) => { try { fs.accessSync(p, fs.constants.X_OK); return fs.statSync(p).isFile(); } catch { return false; } };
    const set = vscode.workspace.getConfiguration('nordvest').get<string>('lldbDapPath', '').trim();
    if (set) return usable(set) ? set : undefined;
    if (found && usable(found)) return found;
    const places: string[] = [];
    if (process.platform === 'darwin') {
        try { places.push(execFileSync('/usr/bin/xcrun', ['-f', 'lldb-dap'], { encoding: 'utf8', timeout: 20000, stdio: ['ignore', 'pipe', 'ignore'] }).trim()); } catch { /* No Xcode tools. */ }
        places.push('/opt/homebrew/opt/llvm/bin/lldb-dap', '/usr/local/opt/llvm/bin/lldb-dap', '/Library/Developer/CommandLineTools/usr/bin/lldb-dap');
    }
    const names = ['lldb-dap', ...[22, 21, 20, 19, 18].map(v => `lldb-dap-${v}`)];
    for (const dir of [...(process.env.PATH ?? '').split(path.delimiter), '/usr/bin', '/usr/local/bin'])
        for (const name of names) places.push(path.join(dir, process.platform === 'win32' ? `${name}.exe` : name));
    found = places.find(p => p && usable(p));
    return found;
}

/** The directory each session's program was built in, by the program: deleted when the session ends. */
const scratch = new Map<string, string>();

function fail(message: string, log: vscode.LogOutputChannel, detail?: string): undefined {
    if (detail) { log.error(detail); log.show(true); }
    vscode.window.showErrorMessage(`Nordvest: ${message}`);
    return undefined;
}

export function registerDebugger(context: vscode.ExtensionContext, log: vscode.LogOutputChannel): void {
    const provider: vscode.DebugConfigurationProvider = {
        // F5 with no launch.json: debug the file in the editor.
        resolveDebugConfiguration(_folder, config) {
            if (config.type || config.request || config.name) return config;
            const document = vscode.window.activeTextEditor?.document;
            if (document?.languageId !== 'nordvest') return fail('open a .nv file to debug it.', log);
            return { type: 'nordvest', request: 'launch', name: `Debug ${path.basename(document.uri.fsPath)}`, program: document.uri.fsPath };
        },

        // The configuration names a .nv file; what lldb-dap is given is the program built from it.
        async resolveDebugConfigurationWithSubstitutedVariables(folder, config) {
            const source = typeof config.program === 'string' ? config.program : '';
            if (!source.endsWith('.nv') || !fs.existsSync(source)) return fail(`"program" must be a .nv file: ${source || 'it is not set'}.`, log);
            if (!lldbDap()) return fail('lldb-dap was not found. It comes with LLVM and with Xcode\'s command line tools; its path can be set as nordvest.lldbDapPath.', log);
            await vscode.workspace.saveAll(false);
            const nv = toolchain(context);
            const cwd = typeof config.cwd === 'string' && config.cwd ? config.cwd : folder?.uri.fsPath ?? path.dirname(source);
            const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-debug-'));
            const program = path.join(dir, path.basename(source, '.nv'));
            const run = promisify(execFile);
            try {
                await vscode.window.withProgress({ location: vscode.ProgressLocation.Notification, title: `Building ${path.basename(source)} for debugging…` },
                    () => run(nv.command, [...nv.args, 'build', source, '-g', '-o', program], { cwd, timeout: 300000 }));
                if (!fs.existsSync(program)) throw new Error('nv build wrote no program');
            } catch (e: any) {
                fs.rmSync(dir, { recursive: true, force: true });
                return fail(`${path.basename(source)} could not be built. See the output channel Nordvest.`, log, `${e.stderr ?? ''}${e.stdout ?? ''}`.trim() || String(e.message ?? e));
            }
            const script = await run(nv.command, [...nv.args, 'debug', '--script'], { cwd, timeout: 60000 }).then(r => r.stdout.trim(), () => '');
            scratch.set(program, dir);
            const { stopAtPanic, ...rest } = config;
            return {
                ...rest,
                program, cwd,
                args: Array.isArray(config.args) ? config.args : [],
                initCommands: [...(script && fs.existsSync(script) ? [`command script import "${script}"`] : []), ...(config.initCommands ?? [])],
                // Every panic goes through one function of the runtime: stopping there shows where and with what, before the program is gone.
                preRunCommands: [...(stopAtPanic === false ? [] : [`breakpoint set --name ${PANIC}`]), ...(config.preRunCommands ?? [])],
            };
        },
    };

    context.subscriptions.push(
        vscode.debug.registerDebugConfigurationProvider('nordvest', provider),
        vscode.debug.registerDebugAdapterDescriptorFactory('nordvest', {
            createDebugAdapterDescriptor: () => new vscode.DebugAdapterInlineImplementation(new LldbDap(lldbDap() ?? 'lldb-dap', log)),
        }),
        vscode.debug.onDidTerminateDebugSession(session => {
            const dir = session.type === 'nordvest' ? scratch.get(session.configuration.program) : undefined;
            if (dir) { scratch.delete(session.configuration.program); fs.rmSync(dir, { recursive: true, force: true }); }
        }),
    );
}
