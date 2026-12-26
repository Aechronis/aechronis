import { MapPreparation, buildPreparedRasters, packBucket, collectBuffers } from './map-preparation.mjs';
import { serializeIndex } from './data-index.mjs';
import { fetchJsonUpdate } from './data-refresh.mjs';
import { labelFontReady } from './label-font.mjs';

const preparation = new MapPreparation();
let data;
let initialWorld;
let initialFetch = true;
let lastIndex, lastOpacity, lastBuckets;
const isRecord = value => value !== null && typeof value === 'object' && !Array.isArray(value);
async function prepare(nextData, initial) {
  await labelFontReady;
  const prepared = preparation.prepare(nextData);
  const stable = prepared.index.owner.cells === lastIndex?.owner.cells;
  const dirtyOpacity = Object.fromEntries(Object.entries(prepared.opacity).filter(([boundary, value]) =>
    !stable || value.state !== lastOpacity?.[boundary].state));
  const rasters = buildPreparedRasters(prepared.index, dirtyOpacity);
  const transfer = [];
  const buckets = new Map([...prepared.buckets].flatMap(([key, bucket]) => {
    const old = stable && lastBuckets?.get(key);
    if (old && old.grid === bucket.grid && old.mergedOutlines === bucket.mergedOutlines) return [];
    return [[key, packBucket(bucket, transfer)]];
  }));
  const wire = structuredClone({ index: serializeIndex(prepared.index, { includeCells: !stable }),
    opacity: Object.fromEntries(Object.entries(dirtyOpacity).map(([key, value]) => [key, value.state])),
    initial });
  if (!wire?.index || !wire.opacity || (initial && !wire.initial?.data)) {
    throw new Error('Map preparation data could not be cloned');
  }
  collectBuffers(wire, transfer);
  lastIndex = prepared.index; lastOpacity = prepared.opacity; lastBuckets = prepared.buckets;
  for (const [boundary, image] of Object.entries(rasters.images)) {
    if (image) {
      rasters.images[boundary] = image.transferToImageBitmap();
      transfer.push(rasters.images[boundary]);
    }
  }
  return { result: { ...wire, labels: prepared.labels, buckets, stable, rasters }, transfer };
}
// Serialize mutations even if refresh messages arrive while font/fetch work awaits.
let queue = Promise.resolve();
self.onmessage = ({ data: { id, method, args } }) => {
  queue = queue.then(async () => {
    let preparingInitial = false;
    try {
      let initial;
      let nextData;
      if (method === 'initial') {
        // Keep the large static world download if another startup feed fails.
        // Mutable feeds are fetched again so retries use current ownership.
        const files = ['towns', 'world', 'war', 'buildings', 'outposts', 'warzone'].filter(name => name !== 'world' || !initialWorld);
        const updates = await Promise.all(files.map(name =>
          fetchJsonUpdate(new URL(`nodes/${name}.json`, args.base).href, null, {
            initial: initialFetch, optional: name !== 'towns' && name !== 'world', timeoutMs: 30_000,
          })));
        initialFetch = false;
        nextData = { world: initialWorld, ...Object.fromEntries(files.map((name, i) => [name, updates[i]?.body ?? null])) };
        if (!isRecord(nextData.world?.territories)) nextData.world = null;
        if (!Array.isArray(nextData.outposts)) nextData.outposts = null;
        if (!isRecord(nextData.warzone?.zones)) nextData.warzone = null;
        if (!['towns', 'nations', 'residents'].every(key => isRecord(nextData.towns?.[key]))) nextData.towns = null;
        if (!initialWorld && nextData.world) {
          for (const territory of Object.values(nextData.world.territories || {})) {
            territory.chunks = new Int32Array(territory.chunks || []);
          }
          initialWorld = nextData.world;
        }
        const missing = ['world', 'towns'].filter(name => !nextData[name]);
        if (missing.length) throw new Error(`Map data unavailable: ${missing.join(', ')}`);
        initial = { data: nextData, meta: Object.fromEntries(files.filter(name => name !== 'world')
          .map(name => [name, updates[files.indexOf(name)]?.meta ?? null])) };
      } else if (method === 'prepare') nextData = { ...data, ...args };
      else throw new Error(`Unknown preparation request: ${method}`);
      if (initial) {
        preparingInitial = true;
        // Startup retries also recover failed UI installs, so send a full scene.
        lastIndex = lastOpacity = lastBuckets = null;
      }
      const { result, transfer } = await prepare(nextData, initial);
      self.postMessage({ id, result }, transfer);
      data = nextData;
    } catch (error) {
      // A malformed world can pass the top-level shape check but fail geometry
      // preparation. Fetch its corrected replacement on the next startup retry.
      if (preparingInitial) initialWorld = null;
      // A failed handoff cannot become the baseline for the next delta.
      lastIndex = lastOpacity = lastBuckets = null;
      self.postMessage({ id, error: error.message });
    }
  });
};
