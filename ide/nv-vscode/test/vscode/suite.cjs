// What the extension does in the editor, asked through the editor's own commands.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const vscode = require('vscode');

const root = path.resolve(__dirname, '../../../..');

async function until(what, f, ms = 30000) {
    const end = Date.now() + ms;
    for (;;) {
        const v = await f();
        if (v) return v;
        if (Date.now() > end) throw new Error(`timed out waiting for ${what}`);
        await new Promise(r => setTimeout(r, 100));
    }
}

function place(document, needle) {
    const at = document.getText().indexOf(needle);
    assert.ok(at >= 0, `no ${needle}`);
    return document.positionAt(at);
}

const tests = {
    async 'a program has colours, an outline, hover and a definition'() {
        const document = await vscode.workspace.openTextDocument(path.join(root, 'tests/conformance/contract_requires_ensures.nv'));
        await vscode.window.showTextDocument(document);
        assert.equal(document.languageId, 'nordvest');

        const legend = await until('the legend', () => vscode.commands.executeCommand('vscode.provideDocumentSemanticTokensLegend', document.uri));
        for (const t of ['keyword', 'type', 'function', 'comment', 'string', 'number', 'operator']) assert.ok(legend.tokenTypes.includes(t), t);
        const tokens = await until('the tokens', () => vscode.commands.executeCommand('vscode.provideDocumentSemanticTokens', document.uri));
        const kinds = new Set();
        for (let i = 0; i < tokens.data.length; i += 5) kinds.add(legend.tokenTypes[tokens.data[i + 3]]);
        for (const t of ['keyword', 'type', 'function', 'comment', 'number', 'operator', 'variable', 'property']) assert.ok(kinds.has(t), `no ${t} among the tokens`);

        const symbols = await vscode.commands.executeCommand('vscode.executeDocumentSymbolProvider', document.uri);
        assert.ok(symbols.some(s => s.name.includes('main')), JSON.stringify(symbols.map(s => s.name)));

        // The first call of isqrt, past its declaration.
        const text = document.getText();
        const call = document.positionAt(text.indexOf('isqrt(', text.indexOf('fn main()')) + 1);
        const hovers = await vscode.commands.executeCommand('vscode.executeHoverProvider', document.uri, call);
        assert.ok(hovers.length > 0, 'no hover on the call of isqrt');
        const declared = await vscode.commands.executeCommand('vscode.executeHoverProvider', document.uri, place(document, 'main()'));
        assert.ok(declared.length > 0 && declared[0].contents[0].value.includes('fn main()'), 'no hover on the name main where it is declared');
        const definitions = await vscode.commands.executeCommand('vscode.executeDefinitionProvider', document.uri, call);
        assert.equal(definitions.length, 1);
        assert.equal((definitions[0].range ?? definitions[0].targetRange).start.line, place(document, 'fn isqrt').line);
        assert.deepEqual(vscode.languages.getDiagnostics(document.uri), []);
    },

    async 'an error is reported, and formatting writes the symbols'() {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-vscode-'));
        const file = path.join(dir, 'wrong.nv');
        fs.writeFileSync(file, 'fn main()\n    let x: int = "one"\n    print(x)\n');
        const document = await vscode.workspace.openTextDocument(file);
        await vscode.window.showTextDocument(document);
        const diagnostics = await until('an error', () => { const d = vscode.languages.getDiagnostics(document.uri); return d.length ? d : null; });
        assert.equal(diagnostics[0].range.start.line, 1);

        const ascii = path.join(dir, 'ascii.nv');
        fs.writeFileSync(ascii, 'fn double(n: int) -> int\n    -> n * 2\n');
        const second = await vscode.workspace.openTextDocument(ascii);
        await vscode.window.showTextDocument(second);
        const edits = await until('the formatter', async () => {
            const e = await vscode.commands.executeCommand('vscode.executeFormatDocumentProvider', second.uri, { tabSize: 4, insertSpaces: true });
            return e && e.length ? e : null;
        });
        assert.ok(edits.some(e => e.newText.includes('→')), JSON.stringify(edits));
    },

    async 'Run File builds and runs the program in the editor'() {
        const document = await vscode.workspace.openTextDocument(path.join(root, 'tests/conformance/contract_requires_ensures.nv'));
        await vscode.window.showTextDocument(document);
        const ended = new Promise(resolve => {
            const listener = vscode.tasks.onDidEndTaskProcess(e => { if (e.execution.task.source === 'nv') { listener.dispose(); resolve(e.exitCode); } });
        });
        await vscode.commands.executeCommand('nordvest.run');
        assert.equal(await ended, 0);
    },

    async 'symbols are typed by name and by their ASCII spelling, which is otherwise hinted at'() {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-vscode-'));
        const file = path.join(dir, 'typing.nv');
        fs.writeFileSync(file, 'fn half(n: int) -> int\n    → n div 2\n\nfn main()\n    print(half(4))\n');
        const document = await vscode.workspace.openTextDocument(file);
        const editor = await vscode.window.showTextDocument(document);

        // The hints, each with the fix that writes the symbol.
        const hints = await until('the hints', () => { const d = vscode.languages.getDiagnostics(document.uri); return d.length === 2 ? d : null; });
        assert.deepEqual(hints.map(h => [h.message, h.severity, h.code]), [
            ["'->' can be written '→'", vscode.DiagnosticSeverity.Hint, 'ascii-spelling'], ["'div' can be written '÷'", vscode.DiagnosticSeverity.Hint, 'ascii-spelling']]);
        const actions = await vscode.commands.executeCommand('vscode.executeCodeActionProvider', document.uri, hints[0].range);
        const fix = actions.find(a => a.title === "Write '→'");
        assert.ok(fix, JSON.stringify(actions.map(a => a.title)));
        await vscode.workspace.applyEdit(fix.edit);
        assert.equal(document.lineAt(0).text, 'fn half(n: int) → int');

        // After a backslash, the symbols by name.
        const end = document.lineAt(4).range.end;
        await editor.edit(e => e.insert(end, '\n    let ok = \\fo'));
        const list = await until('the symbols', async () => {
            const l = await vscode.commands.executeCommand('vscode.executeCompletionItemProvider', document.uri, document.lineAt(5).range.end, '\\');
            return l.items.some(i => (i.label.label ?? i.label) === '\\forall') ? l : null;
        });
        const forall = list.items.find(i => (i.label.label ?? i.label) === '\\forall');
        assert.equal(forall.insertText, '∀');
        assert.equal(document.getText(forall.range.replacing ?? forall.range), '\\fo');

        // The last character of an ASCII operator turns it into its symbol.
        const edits = await vscode.commands.executeCommand('vscode.executeFormatOnTypeProvider', document.uri, new vscode.Position(1, 0), '>', { tabSize: 4, insertSpaces: true });
        assert.ok(!edits || edits.length === 0, 'nothing ends there');
        await editor.edit(e => e.insert(document.lineAt(5).range.end, ' x >='));
        const typed = await vscode.commands.executeCommand('vscode.executeFormatOnTypeProvider', document.uri, document.lineAt(5).range.end, '=', { tabSize: 4, insertSpaces: true });
        assert.deepEqual(typed.map(e => e.newText), ['≥']);
        assert.equal(vscode.workspace.getConfiguration('editor', { languageId: 'nordvest' }).get('formatOnType'), true);
        await vscode.commands.executeCommand('workbench.action.files.revert');
    },

    async 'there are buttons to run above main and tests, and declarations are found across the workspace'() {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-vscode-'));
        const file = path.join(dir, 'lenses.nv');
        fs.writeFileSync(file, '@test\nfn works()\n    assert true\n\nfn main()\n    print(1)\n');
        const document = await vscode.workspace.openTextDocument(file);
        await vscode.window.showTextDocument(document);
        const lenses = await until('the buttons', async () => {
            const l = await vscode.commands.executeCommand('vscode.executeCodeLensProvider', document.uri);
            return l && l.length ? l : null;
        });
        assert.deepEqual(lenses.map(l => [l.range.start.line, l.command.title, l.command.command]),
            [[1, 'Run tests', 'nordvest.test'], [4, 'Run', 'nordvest.run'], [4, 'Debug', 'nordvest.debug']]);

        // Pressing one runs the file it is in, which need not be the one in the editor.
        await vscode.commands.executeCommand('workbench.action.closeActiveEditor');
        const ended = new Promise(resolve => {
            const listener = vscode.tasks.onDidEndTaskProcess(e => { if (e.execution.task.source === 'nv') { listener.dispose(); resolve([e.execution.task.name, e.exitCode]); } });
        });
        await vscode.commands.executeCommand(lenses[1].command.command, ...lenses[1].command.arguments);
        assert.deepEqual(await ended, ['run lenses.nv', 0]);

        // The workspace is the repository: its library and its programs are found by name.
        const found = await until('the symbols of the workspace', async () => {
            const l = await vscode.commands.executeCommand('vscode.executeWorkspaceSymbolProvider', 'isqrt');
            return l && l.length ? l : null;
        });
        assert.ok(found.some(s => s.name === 'isqrt' && s.location.uri.fsPath.endsWith('contract_requires_ensures.nv')), JSON.stringify(found.map(s => s.name)));
    },

    async 'a breakpoint stops the program, values are shown as the language writes them, and a panic stops where it happened'() {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-vscode-debug-'));
        const file = path.join(dir, 'prog.nv');
        fs.writeFileSync(file, [
            'fn total(xs: [int]) → int', '    var sum = 0', '    for x ∈ xs', '        sum = sum + x', '    → sum', '',
            'fn main()', '    let xs = [1, 2, 3]', '    let name = "abc"', '    print("total {total(xs)}")', '    let i = 5', '    print(xs[i])', '',
        ].join('\n'));
        const document = await vscode.workspace.openTextDocument(file);
        await vscode.window.showTextDocument(document);

        // What the adapter says to the editor, to read what was printed and why the program stopped.
        const said = [];
        const tracker = vscode.debug.registerDebugAdapterTrackerFactory('nordvest', { createDebugAdapterTracker: () => ({ onDidSendMessage: m => said.push(m) }) });
        const ended = new Promise(resolve => { const l = vscode.debug.onDidTerminateDebugSession(() => { l.dispose(); resolve(true); }); });
        const breakpoint = new vscode.SourceBreakpoint(new vscode.Location(document.uri, new vscode.Position(3, 0)));   // sum = sum + x
        vscode.debug.addBreakpoints([breakpoint]);
        try {
            assert.ok(await vscode.debug.startDebugging(undefined, { type: 'nordvest', request: 'launch', name: 'test', program: file }), 'the session did not start');
            const session = await until('the session', () => vscode.debug.activeDebugSession, 120000);
            let last = 'nowhere';
            const frameAt = line => until(`a stop at line ${line}`, async () => {
                const item = vscode.debug.activeStackItem;
                if (!item || item.frameId === undefined) return null;
                const frames = (await session.customRequest('stackTrace', { threadId: item.threadId })).stackFrames;
                const frame = frames.find(f => f.id === item.frameId);
                last = frame ? `${frame.name}:${frame.line} of ${frames.map(f => f.name).join(' < ')}` : 'no frame';
                return frame && frame.line === line && frame.source && frame.source.path.endsWith('prog.nv') ? frame : null;
            }, 60000).catch(e => { throw new Error(`${e.message}; it is at ${last}`); });
            const variables = async frame => {
                const scopes = (await session.customRequest('scopes', { frameId: frame.id })).scopes;
                const list = (await session.customRequest('variables', { variablesReference: scopes[0].variablesReference })).variables;
                return Object.fromEntries(list.map(v => [v.name, v.value]));
            };

            let frame = await frameAt(4);
            assert.equal(frame.name, 'total');
            assert.deepEqual(await variables(frame), { xs: '[1, 2, 3]', sum: '0', x: '1' });
            assert.equal((await session.customRequest('evaluate', { expression: 'sum + x', frameId: frame.id, context: 'watch' })).result, '1');

            // Without the breakpoint the program runs on to its panic, and stops on the line that caused it,
            // though the frames above it are the runtime's.
            vscode.debug.removeBreakpoints([breakpoint]);
            await vscode.commands.executeCommand('workbench.action.debug.continue');
            frame = await frameAt(12);
            assert.equal(frame.name, 'main');
            assert.deepEqual(await variables(frame), { xs: '[1, 2, 3]', name: '"abc"', i: '5' });
            const output = said.filter(m => m.type === 'event' && m.event === 'output').map(m => m.body.output).join('');
            assert.ok(output.includes('total 6'), output);
            assert.ok(!output.includes('command script import') && !output.includes('breakpoint set'), 'the setup of lldb is not the program\'s output: ' + output);
            assert.ok(output.includes('Stopped at a panic: index 5 out of bounds for length 3'), output);
            const stops = said.filter(m => m.type === 'event' && m.event === 'stopped');
            assert.equal(stops[stops.length - 1].body.description, 'Paused on a panic: index 5 out of bounds for length 3');

            await vscode.commands.executeCommand('workbench.action.debug.continue');
            await ended;
            const exited = said.find(m => m.type === 'event' && m.event === 'exited');
            assert.equal(exited && exited.body.exitCode, 101);
        } finally {
            vscode.debug.removeBreakpoints([breakpoint]);
            if (vscode.debug.activeDebugSession) await vscode.debug.stopDebugging();
            tracker.dispose();
        }
    },

    async 'a program that does not compile is not debugged, and says why'() {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nv-vscode-debug-'));
        const file = path.join(dir, 'wrong.nv');
        fs.writeFileSync(file, 'fn main()\n    let x: int = "one"\n');
        const started = await vscode.debug.startDebugging(undefined, { type: 'nordvest', request: 'launch', name: 'wrong', program: file });
        assert.equal(started, false);
        assert.equal(vscode.debug.activeDebugSession, undefined);
    },

    async 'the language, the extension and its commands are there'() {
        const extension = vscode.extensions.all.find(e => e.packageJSON.name === 'nordvest');
        assert.ok(extension && extension.isActive);
        const languages = await vscode.languages.getLanguages();
        assert.ok(languages.includes('nordvest'));
        const commands = await vscode.commands.getCommands(true);
        for (const c of ['nordvest.run', 'nordvest.test', 'nordvest.debug', 'nordvest.restartServer']) assert.ok(commands.includes(c), c);
    },
};

exports.run = async function () {
    let failed = 0;
    for (const [name, f] of Object.entries(tests)) {
        try { await f(); console.log(`ok - ${name}`); }
        catch (e) { failed++; console.log(`not ok - ${name}\n${e && e.stack || e}`); }
    }
    if (failed) throw new Error(`${failed} of ${Object.keys(tests).length} failed`);
};
