// The grammar's strings and comments against the compiler's lexer, over every program in the
// repository. The grammar is the one description of the syntax that is not the compiler, and the
// editor goes by it when it pairs brackets and quotes; the language server (`nv lsp`) says what
// the lexer saw. Needs the fat JAR: ./gradlew :tools:fatJar in the root of the repository.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname, join, resolve } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

const require = createRequire(import.meta.url);
const rpc = require('vscode-jsonrpc/node');
const oniguruma = require('vscode-oniguruma');
const textmate = require('vscode-textmate');

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '../../..');
const jar = join(root, 'tools/build/libs/nv.jar');

function programs() {
    return ['tests/conformance', 'examples', 'stdlib/std'].flatMap(d =>
        readdirSync(join(root, d)).filter(f => f.endsWith('.nv')).sort().map(f => join(root, d, f)));
}

async function grammar() {
    await oniguruma.loadWASM(readFileSync(require.resolve('vscode-oniguruma/release/onig.wasm')));
    const registry = new textmate.Registry({
        onigLib: Promise.resolve({
            createOnigScanner: patterns => new oniguruma.OnigScanner(patterns),
            createOnigString: s => new oniguruma.OnigString(s),
        }),
        // The C of an @c block is another grammar, which is not loaded here: it stays plain.
        loadGrammar: async scope => scope === 'source.nordvest'
            ? textmate.parseRawGrammar(readFileSync(join(here, '../syntaxes/nordvest.tmLanguage.json'), 'utf8'), 'nordvest.json')
            : null,
    });
    return registry.loadGrammar('source.nordvest');
}

/** What the editor takes a token for, as it does: the innermost scope that says. */
function kindOf(scopes) {
    for (let i = scopes.length - 1; i >= 0; i--) {
        const s = scopes[i];
        if (s.startsWith('comment')) return 'comment';
        if (s.startsWith('meta.embedded') || s.startsWith('punctuation.definition.template-expression')) return 'code';
        if (s.startsWith('string')) return 'string';
    }
    return 'code';
}

/** For each line, a string with one letter for each character: c in a comment, s in a string, a blank elsewhere. */
function byGrammar(g, lines) {
    let state = textmate.INITIAL;
    return lines.map(line => {
        const r = g.tokenizeLine(line, state);
        state = r.ruleStack;
        const out = Array(line.length).fill(' ');
        for (const t of r.tokens) {
            const k = kindOf(t.scopes);
            if (k !== 'code') out.fill(k[0], t.startIndex, Math.min(t.endIndex, line.length));
        }
        return out.join('');
    });
}

function byLexer(data, types, lines) {
    const out = lines.map(l => Array(l.length).fill(' '));
    let line = 0, char = 0;
    for (let i = 0; i < data.length; i += 5) {
        line += data[i];
        char = data[i] === 0 ? char + data[i + 1] : data[i + 1];
        const type = types[data[i + 3]];
        const k = type === 'comment' ? 'c' : type === 'string' || type === 'escapeSequence' ? 's' : null;
        if (k) out[line].fill(k, char, char + data[i + 2]);
    }
    return out.map(l => l.join(''));
}

test('strings and comments are where the lexer says', { skip: existsSync(jar) ? false : `no ${jar}` }, async () => {
    const g = await grammar();
    const server = spawn('java', ['-jar', jar, 'lsp'], { stdio: ['pipe', 'pipe', 'inherit'] });
    const connection = rpc.createMessageConnection(new rpc.StreamMessageReader(server.stdout), new rpc.StreamMessageWriter(server.stdin));
    connection.listen();
    try {
        const init = await connection.sendRequest('initialize', { processId: process.pid, rootUri: null, capabilities: {} });
        const types = init.capabilities.semanticTokensProvider.legend.tokenTypes;
        await connection.sendNotification('initialized', {});
        const wrong = [];
        const files = programs();
        assert.ok(files.length > 150, `only ${files.length} programs found`);
        for (const file of files) {
            const text = readFileSync(file, 'utf8');
            const uri = pathToFileURL(file).toString();
            await connection.sendNotification('textDocument/didOpen', { textDocument: { uri, languageId: 'nordvest', version: 1, text } });
            const tokens = await connection.sendRequest('textDocument/semanticTokens/full', { textDocument: { uri } });
            await connection.sendNotification('textDocument/didClose', { textDocument: { uri } });
            const lines = text.split(/\r\n|\r|\n/);
            const mine = byGrammar(g, lines), theirs = byLexer(tokens.data, types, lines);
            for (let i = 0; i < lines.length; i++) {
                // White space at the end of a line is in nobody's token.
                const a = mine[i].slice(0, lines[i].trimEnd().length), b = theirs[i].slice(0, lines[i].trimEnd().length);
                if (a !== b) wrong.push(`${file}:${i + 1}\n    ${lines[i]}\n    ${a}  (grammar)\n    ${b}  (lexer)`);
            }
        }
        assert.equal(wrong.length, 0, `${wrong.length} lines differ:\n${wrong.slice(0, 12).join('\n')}`);
    } finally {
        try { await connection.sendRequest('shutdown'); await connection.sendNotification('exit'); } catch { /* It is gone already. */ }
        connection.dispose();
        server.kill();
    }
});
