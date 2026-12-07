/** Updates the offline GLSL catalog from the Khronos OpenGL Reference Pages. */
import { writeFileSync } from 'node:fs';
const groups = [
  ['radians degrees', 'Convert angles between radians and degrees.', '在弧度与角度之间转换。'],
  ['sin cos tan', 'Evaluate the trigonometric function on angles in radians.', '计算三角函数，输入角以弧度为单位。'],
  ['asin acos atan', 'Return an inverse trigonometric angle in radians.', '计算反三角函数，返回以弧度表示的角。'],
  ['sinh cosh tanh asinh acosh atanh', 'Evaluate the hyperbolic or inverse hyperbolic function.', '计算双曲函数或反双曲函数。'],
  ['pow', 'Raise x to the power y.', '计算 x 的 y 次幂。'],
  ['exp exp2 log log2', 'Evaluate the exponential or logarithm for the indicated base.', '计算指定底数的指数或对数。'],
  ['sqrt inversesqrt', 'Compute a square root or its reciprocal.', '计算平方根或平方根的倒数。'],
  ['abs', 'Return the absolute value of each component.', '返回每个分量的绝对值。'],
  ['sign', 'Return −1, 0 or 1 according to each component’s sign.', '根据各分量的符号返回 −1、0 或 1。'],
  ['floor trunc round roundEven ceil fract', 'Round components according to the function, or extract their fractional parts.', '按函数定义舍入各分量，或提取其小数部分。'],
  ['mod modf', 'Compute a remainder using floor division or split into integral and fractional parts.', '按向下取整除法求余数，或将数值拆成整数和小数部分。'],
  ['min max', 'Select the smaller or larger value for each component.', '逐分量选取较小值或较大值。'],
  ['clamp', 'Restrict each component to the inclusive range from minVal to maxVal.', '将每个分量限制在 minVal 到 maxVal 的闭区间内。'],
  ['mix', 'Interpolate between x and y using a numeric weight, or select components using a boolean mask.', '用数值权重在 x 和 y 之间插值，或用布尔掩码逐分量选择。'],
  ['step', 'Return 0 when x is below edge and 1 otherwise.', 'x 小于 edge 时返回 0，否则返回 1。'],
  ['smoothstep', 'Apply a smooth Hermite transition between the two edges.', '在两个边界之间执行平滑的 Hermite 插值。'],
  ['isnan isinf', 'Test components for NaN or infinity.', '逐分量判断是否为 NaN 或无穷大。'],
  ['floatBitsToInt floatBitsToUint intBitsToFloat uintBitsToFloat', 'Reinterpret the bits of the value as the return type.', '将原有位模式重新解释为返回类型。'],
  ['fma', 'Compute a × b + c as a fused operation.', '以融合运算计算 a × b + c。'],
  ['frexp ldexp', 'Split a number into significand and exponent, or scale by a power of two.', '拆分有效数和指数，或按二的幂缩放。'],
  ['packUnorm packSnorm unpackUnorm unpackSnorm packHalf2x16 unpackHalf2x16 packDouble2x32 unpackDouble2x32', 'Convert between components and a packed representation.', '在独立分量与打包表示之间转换。'],
  ['length', 'Return the Euclidean length of the vector.', '返回向量的欧几里得长度。'],
  ['distance', 'Return the Euclidean distance between two points.', '返回两点之间的欧几里得距离。'],
  ['dot', 'Return the sum of the products of corresponding components.', '返回对应分量乘积之和。'],
  ['cross', 'Return the cross product of two three-component vectors.', '返回两个三分量向量的叉积。'],
  ['normalize', 'Return a unit vector in the same direction.', '返回同方向的单位向量。'],
  ['faceforward', 'Orient the normal according to the incident direction and reference normal.', '根据入射方向和参考法线调整法线朝向。'],
  ['reflect', 'Reflect an incident vector about the given normal.', '根据给定法线计算入射向量的反射方向。'],
  ['refract', 'Return a refracted vector using the ratio of refractive indices.', '根据折射率比值计算折射向量。'],
  ['matrixCompMult outerProduct transpose determinant inverse', 'Perform the named matrix operation.', '执行函数名所示的矩阵运算。'],
  ['lessThan lessThanEqual greaterThan greaterThanEqual equal notEqual', 'Compare corresponding vector components and return boolean components.', '比较向量的对应分量并返回布尔向量。'],
  ['any all not', 'Test or negate the components of a boolean vector.', '对布尔向量做归约判断或逐分量取反。'],
  ['texture textureProj textureLod textureOffset textureProjOffset textureLodOffset textureProjLod textureProjLodOffset textureGrad textureGradOffset textureProjGrad textureProjGradOffset', 'Sample a texture using the coordinates and the supplied projection, LOD, gradient or offset parameters.', '按照坐标及提供的投影、细节级别、梯度或偏移参数采样纹理。'],
  ['texelFetch texelFetchOffset', 'Fetch a texel at integer coordinates with the selected mip level, sample or offset.', '按整数坐标及指定的 mip 层、样本或偏移读取纹素。'],
  ['textureSize textureQueryLod textureQueryLevels textureSamples', 'Query texture dimensions, level of detail, mip levels or sample count.', '查询纹理尺寸、细节级别、mip 层数或样本数。'],
  ['textureGather textureGatherOffset textureGatherOffsets', 'Gather a component from neighboring texels.', '收集相邻纹素的指定分量。'],
  ['dFdx dFdy fwidth', 'Calculate fragment derivatives across the screen or combine their absolute magnitudes.', '计算沿屏幕方向的片元导数，或组合导数的绝对值。'],
  ['interpolateAtCentroid interpolateAtSample interpolateAtOffset', 'Evaluate a fragment input at the specified interpolation location.', '在指定插值位置计算片元输入。'],
  ['uaddCarry usubBorrow umulExtended imulExtended', 'Perform integer arithmetic with carry, borrow or extended precision.', '执行带进位、借位或扩展精度的整数运算。'],
  ['bitfieldExtract bitfieldInsert bitfieldReverse bitCount findLSB findMSB', 'Extract, insert, reverse, count or locate bits in integer components.', '在整数分量中提取、插入、翻转、计数或查找位。'],
  ['imageSize imageSamples imageLoad imageStore', 'Query, read or write an image through an image variable.', '通过 image 变量查询、读取或写入图像。'],
  ['atomicCounter atomicCounterIncrement atomicCounterDecrement atomicAdd atomicMin atomicMax atomicAnd atomicOr atomicXor atomicExchange atomicCompSwap imageAtomicAdd imageAtomicMin imageAtomicMax imageAtomicAnd imageAtomicOr imageAtomicXor imageAtomicExchange imageAtomicCompSwap', 'Perform an atomic operation on a counter, integer or image texel.', '对计数器、整数或图像纹素执行原子操作。'],
  ['barrier memoryBarrier memoryBarrierAtomicCounter memoryBarrierBuffer memoryBarrierImage memoryBarrierShared groupMemoryBarrier', 'Synchronize invocations or control visibility of memory accesses.', '同步着色器调用或控制内存访问的可见性。'],
  ['noise', 'Return a noise value as defined by GLSL.', '返回 GLSL 定义的噪声值。'],
  ['texture1D texture1DProj texture1DLod texture1DProjLod texture2D texture2DProj texture2DLod texture2DProjLod texture3D texture3DProj texture3DLod texture3DProjLod textureCube textureCubeLod shadow1D shadow2D shadow1DProj shadow2DProj', 'Sample using the legacy texture lookup interface.', '使用旧版纹理查找接口采样。'],
];

const api = 'https://raw.githubusercontent.com/KhronosGroup/OpenGL-Refpages/';
const pinned = 'main';
const page = 'https://registry.khronos.org/OpenGL-Refpages/';
const glslSpec = 'https://registry.khronos.org/OpenGL/specs/gl/GLSLangSpec.4.60.pdf';
const clean = value => value.replace(/<[^>]*>/g, '').replace(/&(?:gt|lt|amp);/g, m => ({'&gt;':'>','&lt;':'<','&amp;':'&'})[m]).replace(/\s+/g, ' ').trim();
const names = value => clean(value).split(',').map(x => x.trim());
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
const queue = groups.flatMap(([group, en, zh]) => group.split(' ').map(name => ({ name, en, zh })));
const docs = new Map();
const workers = Array.from({ length: 8 }, async () => {
  while (queue.length) {
    const { name: file, en, zh } = queue.shift();
    let response;
    let edition;
    for (edition of ['gl4', 'gl2.1']) {
      for (let retry = 0; retry < 3; retry++) {
        try {
          response = await fetch(api + pinned + '/' + edition + '/' + file + '.xml');
          if (response.ok || response.status === 404) break;
        } catch (error) {
          if (retry === 2) throw error;
        }
        await delay(300);
      }
      if (response.ok) break;
      if (response.status !== 404) throw new Error(file + ' ' + response.status);
    }
    if (!response?.ok) continue;
    const body = await response.text();
    const table = [...body.matchAll(/<row>\s*<entry>([\s\S]*?)<\/entry>[\s\S]*?@role=['"](\d+)['"][\s\S]*?<\/row>/g)];
    for (const [, prototype] of body.matchAll(/<funcprototype>([\s\S]*?)<\/funcprototype>/g)) {
      const fn = prototype.match(/<funcdef>([\s\S]*?)<function>(\w+)<\/function>/);
      if (!fn || fn[2].startsWith('gl')) continue;
      const [, type, name] = fn;
      const params = [...prototype.matchAll(/<paramdef>([\s\S]*?)<\/paramdef>/g)].map(m => clean(m[1]));
      const signature = clean(type) + ' ' + name + '(' + params.join(', ') + ')';
      const groupTypes = [...signature.matchAll(/\bgen([DUIB]?)Type\b/g)].map(m => m[0]);
      if (groupTypes.length > 1 && groupTypes.includes('genBType') && (name === 'mix')) groupTypes.splice(groupTypes.indexOf('genBType'), 1);
      const matching = table.filter(m => names(m[1]).some(x => {
        if (!x.startsWith(name) || /^\w/.test(x.slice(name.length))) return false;
        if (!x.includes('(')) return true;
        return groupTypes.some(t => x.includes(t)) || params.some(p => x.includes(p.split(' ')[0]));
      }));
      let min = matching.length ? Math.min(...matching.map(m => Number(m[2]) * 10)) : edition === 'gl2.1' ? 110 : 130;
      if (/^(?:noise\d|(?:texture[123]D|textureCube|shadow[12]D))/.test(name)) min = 110;
      const fragment = /^(?:dFd[xy]|fwidth|interpolateAt)/.test(name);
      const max = edition === 'gl2.1' && !name.startsWith('noise') ? 120 : 460;
      const doc = docs.get(name) ?? { en, zh, url: page + edition + '/html/' + file + '.xhtml', overloads: [] };
      if (!doc.overloads.some(o => o.signature === signature)) doc.overloads.push({ signature, min, max, fragment });
      docs.set(name, doc);
    }
  }
});
await Promise.all(workers);
if (docs.size < 90) throw new Error('Incomplete reference download (' + docs.size + ' functions)');
for (const [name, doc] of docs) {
  if (name.startsWith('noise')) doc.url = glslSpec;
}
writeFileSync(new URL('../shared/src/main/resources/shaders/glsl.json', import.meta.url),
  '{\n' + [...docs].sort(([a], [b]) => a.localeCompare(b, 'en')).map(([name, doc]) => '  ' + JSON.stringify(name) + ': ' + JSON.stringify(doc)).join(',\n') + '\n}\n');
