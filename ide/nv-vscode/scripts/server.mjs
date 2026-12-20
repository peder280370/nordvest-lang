// Puts the toolchain into the extension: server/nv.jar is what it runs when no other nv is named.
import { copyFileSync, existsSync, mkdirSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const jar = resolve(here, '../../../tools/build/libs/nv.jar');
if (!existsSync(jar)) {
    console.error(`No ${jar}. Build it first, in the root of the repository: ./gradlew :tools:fatJar`);
    process.exit(1);
}
mkdirSync(resolve(here, '../server'), { recursive: true });
copyFileSync(jar, resolve(here, '../server/nv.jar'));
console.log('server/nv.jar');
