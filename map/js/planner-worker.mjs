import { buildIndex, buildNationLabels, buildOutlineSegments, serializeIndex } from './data-index.mjs';
import { INTERIOR_OPACITY, prepareBuckets, packBucket, buildPreparedRasters, packLines, collectBuffers } from './map-preparation.mjs';
import { mergeLineSegments } from './overlay-geometry.mjs';
import { buildNationOpacity } from './nation-opacity.mjs';
import { labelFontReady } from './label-font.mjs';
import { MAP_BOUNDS, WORLD_WIDTH } from './map-config.mjs';

// Other nations fade towards their middle. The planned nation is even, so that
// town colours stay apart and names and terrain stay readable everywhere.
const PLAN_OPACITY = 0.65;

async function download(url) {
  const response = await fetch(url);
  if (!response.ok) throw new Error(`The map data could not be loaded (HTTP ${response.status}).`);
  // A compressed response counts fewer bytes than arrive here.
  const total = response.headers.get('Content-Encoding') ? 0 : Number(response.headers.get('Content-Length'));
  const decoder = new TextDecoder();
  const reader = response.body.getReader();
  let source = '', loaded = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return JSON.parse(source + decoder.decode());
    source += decoder.decode(value, { stream: true });
    loaded += value.length;
    self.postMessage({ progress: { loaded, total: loaded <= total ? total : 0 } });
  }
}

// Split the borders into those around the nation and those inside it.
function nationLines(index, segments, nation) {
  const { owner } = index;
  const chunksAround = WORLD_WIDTH / 16;
  const isNation = (cx, cz) => {
    const id = owner.getId(cx, cz) || owner.getId(cx - chunksAround, cz) || owner.getId(cx + chunksAround, cz);
    return nation.has(owner.records[id]?.territoryId);
  };
  const outer = [], inner = [];
  for (const segment of segments) {
    const horizontal = segment.z0 === segment.z1;
    const cx = Math.min(segment.x0, segment.x1) / 16, cz = Math.min(segment.z0, segment.z1) / 16;
    const a = isNation(cx, cz), b = horizontal ? isNation(cx, cz - 1) : isNation(cx - 1, cz);
    if (a && b) inner.push(segment);
    else if (a || b) outer.push(segment);
  }
  return { outer: mergeLineSegments(outer), inner: mergeLineSegments(inner) };
}

// The world map's own data shape, with one town per nation.
function asTowns(nations) {
  const known = nations.filter(({ name }, i) => nations.findIndex(other => other.name === name) === i);
  return {
    towns: Object.fromEntries(known.map(({ nodes }, i) => [`nation-${i}`, { territories: nodes }])),
    nations: Object.fromEntries(known.map(({ name, color }, i) => [name, { towns: [`nation-${i}`], color }])),
  };
}

// `nations` starts with the planned nation.
self.onmessage = async ({ data: { url, nations } }) => {
  try {
    const world = await download(url);
    if (!world?.territories || typeof world.territories !== 'object') throw new Error('The map data is not valid.');
    self.postMessage({ preparing: true });
    for (const territory of Object.values(world.territories)) {
      territory.chunks = new Int32Array(territory.chunks || []);
    }
    await labelFontReady;
    const index = buildIndex({ world, towns: asTowns(nations) });
    const { owner } = index;
    const planned = new Set(nations[0].nodes);
    const segments = buildOutlineSegments(index, MAP_BOUNDS);
    const lines = nationLines(index, segments, planned);
    const nationOpacity = buildNationOpacity(index, MAP_BOUNDS, INTERIOR_OPACITY);
    const { images, colors } = buildPreparedRasters(index, { nation: (cx, cz) =>
      planned.has(owner.records[owner.getId(cx, cz)]?.territoryId)
        ? PLAN_OPACITY : nationOpacity(cx, cz) });
    if (!images.nation) throw new Error('The map data has no nodes.');
    const transfer = [];
    const result = {
      labels: buildNationLabels(index),
      buckets: new Map([...prepareBuckets(index, segments)].map(([key, bucket]) => [key, packBucket(bucket, transfer)])),
      index: serializeIndex(index),
      raster: images.nation.transferToImageBitmap(),
      colors,
      outer: packLines(lines.outer, transfer),
      inner: packLines(lines.inner, transfer),
      definitions: world.nodes || {},
      territories: world.territories,
    };
    transfer.push(result.raster);
    collectBuffers(result.index.owner.cellList, transfer);
    for (const { chunks } of Object.values(world.territories)) transfer.push(chunks.buffer);
    self.postMessage({ result }, transfer);
  } catch (error) {
    self.postMessage({ error: error.message });
  }
};
