/** Generate asset names and declaration signatures from verified Mojang client jars.
 * Usage: node scripts/generate-shader-index.mjs <directory containing the four version-named jars>
 */
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { createHash } from 'node:crypto';
import { inflateRawSync } from 'node:zlib';

const versions = {
  '1.21.8': 'a19d9badbea944a4369fd0059e53bf7286597576',
  '26.1': '191771837687b766537a8c4607cb6fad79c533a1',
  '26.2': '2dc72797acbc1b63fc16a11c4ac393605f453754',
  '26.3': 'e877b6a07acd633fb3bb475002175cec036e7b87',
};
const assetsPattern = /^[^/]+\/(?:shaders\/.*\.(?:vsh|fsh|glsl)|post_effect\/.*\.json|textures\/.*\.png)$/;

function zipEntries(bytes) {
  const end = bytes.lastIndexOf(Buffer.from([80, 75, 5, 6]));
  const entries = new Map();
  for (let offset = bytes.readUInt32LE(end + 16); offset + 46 <= bytes.length && bytes.readUInt32LE(offset) === 0x02014b50;) {
    const length = bytes.readUInt16LE(offset + 28);
    const name = bytes.toString('utf8', offset + 46, offset + 46 + length);
    const start = bytes.readUInt32LE(offset + 42);
    const localHeader = 30 + bytes.readUInt16LE(start + 26) + bytes.readUInt16LE(start + 28);
    const size = bytes.readUInt32LE(offset + 20);
    const method = bytes.readUInt16LE(offset + 10);
    entries.set(name, () => {
      const data = bytes.subarray(start + localHeader, start + localHeader + size);
      return (method === 8 ? inflateRawSync(data) : data).toString('utf8');
    });
    offset += 46 + length + bytes.readUInt16LE(offset + 30) + bytes.readUInt16LE(offset + 32);
  }
  return entries;
}

function declarations(source) {
  const imports = [...source.matchAll(/^\s*#\s*(?:moj_import|include)\s+<([^>]+)>/gm)].map(match => match[1]);
  const macros = [...new Set([...source.matchAll(/^[ \t]*#[ \t]*define[ \t]+([A-Za-z_]\w*)/gm)].map(match => match[1]))];
  source = source.replace(/\/\*[\s\S]*?\*\/|\/\/[^\n]*|^[ \t]*#(?:\\\r?\n|[^\r\n])*/gm, '');
  const symbols = [];
  const members = {};
  const ports = [];
  function variable(declaration, sink) {
    const match = declaration.match(/(?:^|\s)(\w+)\s+(\w+)\s*(\[[^\]]*\])?\s*(?:=|$)/);
    if (!match) return;
    const [, type, name, array = ''] = match;
    sink.push({ name, type: type + array, signature: type + ' ' + name + array, category: 'variable', offset: 0 });
    const direction = declaration.match(/(?:^|\s)(in|out)\s/);
    if (sink === symbols && direction) {
      const location = declaration.match(/\blocation\s*=\s*(\d+)/);
      ports.push({ direction: direction[1], name, type: type + array, ...(location && { location: Number(location[1]) }), start: 0, end: 0 });
    }
  }

  let depth = 0, start = 0, block;
  for (let i = 0; i < source.length; i++) {
    if (source[i] === '{' && depth++ === 0) {
      const header = source.slice(start, i).trim();
      const fn = header.match(/(\w+)\s+(\w+)\s*\(([^()]*)\)\s*$/);
      if (fn && fn[2] !== 'layout') {
        const [, type, name, params] = fn;
        symbols.push({ name, type, signature: type + ' ' + name + '(' + params.replace(/\s+/g, ' ').trim() + ')', category: 'function', offset: 0 });
        block = undefined;
      } else {
        const name = header.match(/(?:^|\s)(\w+)$/)?.[1];
        block = name && { name, start: i + 1, structure: /\bstruct\b/.test(header) };
      }
    } else if (source[i] === '}' && --depth === 0) {
      if (!block) { start = i + 1; continue; }
      const { name } = block;
      const fields = [];
      source.slice(block.start, i).split(';').forEach(field => variable(field.trim(), fields));
      if (fields.length) {
        members[name] = fields;
        symbols.push({ name, type: name, signature: name, category: 'type', offset: 0 });
        const instance = source.slice(i + 1).match(/^\s*(\w+)/)?.[1];
        if (instance) variable(name + ' ' + instance, symbols);
        else if (!block.structure) symbols.push(...fields);
      }
      start = i + 1;
    } else if (source[i] === ';' && depth === 0) {
      variable(source.slice(start, i).trim(), symbols);
      start = i + 1;
    }
  }
  return { imports, macros, symbols, members, ports };
}

const output = new URL('../shared/src/main/resources/shaders/', import.meta.url);
mkdirSync(output, { recursive: true });
for (const [version, expected] of Object.entries(versions)) {
  const data = readFileSync(join(process.argv[2], version + '.jar'));
  if (createHash('sha1').update(data).digest('hex') !== expected) throw new Error('Unexpected client for ' + version);
  const entries = zipEntries(data);
  const assets = [];
  const shaders = {};
  const effects = {};
  for (const [name, read] of entries) {
    if (!name.startsWith('assets/')) continue;
    const asset = name.slice('assets/'.length);
    if (!assetsPattern.test(asset)) continue;
    assets.push(asset);
    if (/\.(?:vsh|fsh|glsl)$/.test(name)) shaders[asset] = declarations(read());
    if (asset.includes('/post_effect/')) {
      effects[asset] = JSON.parse(read()).passes.map(({ vertex_shader, fragment_shader }) => ({
        vertex: stageAsset(vertex_shader, 'vsh'), fragment: stageAsset(fragment_shader, 'fsh'),
      }));
    }
  }
  const macros = new Set();
  for (const name of Object.keys(shaders)) {
    for (const match of entries.get('assets/' + name)().matchAll(/^\s*#\s*(?:if|elif|ifdef|ifndef)\s+([^\r\n]+)/gm)) {
      for (const word of match[1].match(/\b[A-Z][A-Z0-9_]*\b/g) ?? []) {
        if (!word.startsWith('GL_')) macros.add(word);
      }
    }
  }
  const json = JSON.stringify({ assets: assets.sort(), shaders, effects, macros: [...macros].sort() });
  writeFileSync(new URL(version + '.json', output), json + '\n');
}

function stageAsset(id, extension) {
  const namespaced = id.includes(':') ? id : 'minecraft:' + id;
  return namespaced.replace(':', '/shaders/') + '.' + extension;
}
