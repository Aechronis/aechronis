import { Deck } from '@deck.gl/core';
import { LineLayer } from '@deck.gl/layers';
import { Matrix4 } from '@math.gl/core';
import { AttackMask } from './attack-mask.mjs';
import { satelliteLayer, satelliteOverviewLayer } from './bing-tiles.mjs';
import { chunkCanvas, hydrateIndex } from './data-index.mjs';
import { worldLayers } from './layer-copies.mjs';
import { MAP_BOUNDS, WORLD_WIDTH, VIEW_MAX_ZOOM, SCROLL_ZOOM_SPEED } from './map-config.mjs';
import { MapView, MapController, clampMapTarget } from './map-view.mjs';
import { RelationBitmapLayer } from './relation-raster.mjs';
import { ResourceIcons } from './resource-icons.mjs';
import { overviewZoom, minimumViewZoom, clampScreenZoom, resizeScreenZoom } from './responsive-zoom.mjs';
import { chunkBoundary, selectionBorderLayers } from './selection-borders.mjs';
import { SpatialOverlayCache } from './spatial-overlays.mjs';
import { buildTerritoryResources } from './territory-resources.mjs';
import { worldCopies, wrapX, wrappedIntervals } from './world-wrap.mjs';
import { zoomDetailOpacity, chunkDetailOpacity, zoomOpacityFade } from './zoom-opacity.mjs';
import { TERRITORY_BORDER_COLOR, CHUNK_BORDER_COLOR, homesLayer, capitalStarsLayer, townDetailLayers,
  nationLabelsLayer } from './map-layers.mjs';

const CHUNKS_AROUND = WORLD_WIDTH / 16;
// Marks the planned nation's nodes in the colour table; not visibly transparent.
const PLANNED_ALPHA = 253;
// The planned nation shows its node borders from farther away than the world
// map does, because planning happens at the zoom that fits the whole nation.
const INNER_BORDER_ZOOM = -5;
const PIXEL_LINES = { getSourcePosition: d => [d.x0, d.z0], getTargetPosition: d => [d.x1, d.z1],
  widthUnits: 'pixels', pickable: false };

// The world map's fill, except that town colours don't fade while zooming in.
class PlanRasterLayer extends RelationBitmapLayer {
  static layerName = 'PlanRasterLayer';
  getShaders() {
    const shaders = super.getShaders();
    return { ...shaders, fs: shaders.fs.replace('smoothNationAlpha(uv, encoded.b) *', `smoothNationAlpha(uv, encoded.b)
          * (texelFetch(relationPalette, paletteIndex, 0).a < 0.998 ? 1.0 / (1.0 - nationFill.fade) : 1.0) *`) };
  }
}

// `world` is the worker's result and `nodes` the planned nation's node ids. `painter` decides what a pointer does:
// active() tells whether a drag paints; start/paint/end/cancel follow one drag.
export function createPlannerMap({ parent, world, nodes, overview, painter, onHover, onPick, onReady, freeArea }) {
  const { territories } = world;
  const index = hydrateIndex(world.index);
  const { owner } = index;
  const planned = new Set(nodes.filter(id => territories[id]));
  const recordOf = new Map();
  owner.records.forEach((record, i) => { if (planned.has(record?.territoryId)) recordOf.set(record.territoryId, i); });

  // One colour per node. Painting uploads only this small table.
  const rows = Math.ceil(owner.records.length / 256);
  const colors = new Uint8ClampedArray(256 * rows * 4);
  world.colors.forEach((color, i) => colors.set(color, i * 4));
  let palette = null;
  function setColor(id, color) {
    const record = recordOf.get(id);
    if (record === undefined) return;
    colors.set([...color, PLANNED_ALPHA], record * 4);
    palette = null;
    redraw();
  }

  const mask = new AttackMask(index);
  const resources = buildTerritoryResources({ territories, nodes: world.definitions });
  const icons = new ResourceIcons(() => redraw());
  const spatial = new SpatialOverlayCache(world.buckets);
  let towns = { named: [], marked: [], capitals: [], stars: [] };
  let changed = [], cursor = [], showResources = false, ready = false;

  let width = window.innerWidth;
  let viewState = clamp(cameraFor([...planned]));

  function clamp(state) {
    return clampMapTarget(clampScreenZoom(state, width, minimumViewZoom(width, window.innerHeight), VIEW_MAX_ZOOM),
      window.innerHeight);
  }

  // The camera that fits these nodes into the part of the window without a panel.
  function cameraFor(ids) {
    const columns = new Uint8Array(CHUNKS_AROUND);
    const left = MAP_BOUNDS[0] / 16;
    let top = Infinity, bottom = -Infinity;
    for (const id of ids) {
      const { chunks } = territories[id];
      for (let i = 0; i < chunks.length; i += 2) {
        columns[wrapX(chunks[i], left, left + CHUNKS_AROUND) - left] = 1;
        top = Math.min(top, chunks[i + 1]);
        bottom = Math.max(bottom, chunks[i + 1] + 1);
      }
    }
    if (bottom < top) return { target: [0, 0, 0], zoom: -10 };
    // The widest empty stretch lies outside the nation, even when the nation
    // itself continues over the date line.
    const used = [...columns.keys()].filter(x => columns[x]);
    let start = used[0], gap = used[0] + CHUNKS_AROUND - used.at(-1);
    for (let i = 1; i < used.length; i++) {
      if (used[i] - used[i - 1] > gap) { gap = used[i] - used[i - 1]; start = used[i]; }
    }
    const span = CHUNKS_AROUND - gap + 1;
    const area = freeArea();
    const zoom = Math.min(-0.5, Math.log2(Math.min(area.width / (span * 16), area.height / ((bottom - top) * 16)) * 0.9));
    const scale = 2 ** zoom;
    return { zoom, zoomX: zoom, zoomY: zoom, target: [
      (left + start + span / 2) * 16 - (area.x + area.width / 2 - window.innerWidth / 2) / scale,
      (top + bottom) * 8 - (area.y + area.height / 2 - window.innerHeight / 2) / scale, 0] };
  }

  function moveCamera(state) {
    viewState = clamp({ ...viewState, ...state, transitionDuration: 0 });
    deck.setProps({ viewState });
    redraw();
  }

  function layers() {
    palette ||= (() => {
      const { buf, commit } = chunkCanvas(256, rows);
      buf.set(colors);
      return commit();
    })();
    const half = window.innerWidth / 2 / 2 ** viewState.zoom + 64;
    const copies = worldCopies(viewState.target[0] - half, viewState.target[0] + half, MAP_BOUNDS[0], MAP_BOUNDS[2]);
    const zoom = viewState.zoom;
    const innerOpacity = zoomDetailOpacity(zoom, INNER_BORDER_ZOOM);
    const chunkOpacity = chunkDetailOpacity(zoom, VIEW_MAX_ZOOM);
    const outlineZoom = showResources ? -4 : -2;
    const halfHeight = window.innerHeight / 2 / 2 ** zoom + 64;
    spatial.updateVisible(wrappedIntervals(viewState.target[0] - half, viewState.target[0] + half, MAP_BOUNDS[0], MAP_BOUNDS[2]),
      viewState.target[1] - halfHeight, viewState.target[1] + halfHeight,
      { grid: chunkOpacity > 0, outlines: zoom >= outlineZoom, zoom });
    // The look of a selected nation, with a minimum width so that it also
    // stands out at the zoom that fits a large nation.
    const [cursorBorder, glow, border] = selectionBorderLayers(world.outer, cursor);
    const overlay = [
      ...spatial.gridLayers(CHUNK_BORDER_COLOR).map(layer => layer.clone({ opacity: chunkOpacity })),
      ...spatial.outlineLayers(TERRITORY_BORDER_COLOR)
        .map(layer => layer.clone({ opacity: zoomDetailOpacity(zoom, outlineZoom) })),
      new PlanRasterLayer({ id: 'nodes', image: world.raster, palette, attackMask: mask,
        fillFade: zoomOpacityFade(zoom - overviewZoom(window.innerHeight), SCROLL_ZOOM_SPEED),
        bounds: [index.minCx * 16, (index.maxCz + 1) * 16, (index.maxCx + 1) * 16, index.minCz * 16],
        textureParameters: { magFilter: 'nearest', minFilter: 'nearest' } }),
      innerOpacity > 0 && new LineLayer({ ...PIXEL_LINES, id: 'node-borders', data: world.inner,
        getColor: TERRITORY_BORDER_COLOR, getWidth: 1, opacity: innerOpacity }),
      chunkOpacity > 0 && homesLayer(index.homes)?.clone({ opacity: chunkOpacity }),
      glow.clone({ widthMinPixels: 10 }),
      border.clone({ widthMinPixels: 2 }),
      changed.length && new LineLayer({ ...PIXEL_LINES, id: 'changed-shadow', data: changed, getColor: [0, 0, 0, 255], getWidth: 7 }),
      changed.length && new LineLayer({ ...PIXEL_LINES, id: 'changed', data: changed, getColor: [255, 255, 255, 255], getWidth: 3 }),
      cursorBorder.clone({ widthMinPixels: 3 }),
      !showResources && nationLabelsLayer(world.labels, zoom),
      ...(showResources ? icons.layers(resources, zoom) : []),
      capitalStarsLayer(towns.stars),
      ...townDetailLayers(towns.named, towns.capitals, towns.marked),
    ].filter(Boolean);
    const copyProps = (layer, copy) => ({
      modelMatrix: new Matrix4().translate([copy * WORLD_WIDTH, 0, 0]),
      parameters: { ...layer.props.parameters, depthCompare: 'always', depthWriteEnabled: false },
    });
    return [...worldLayers([satelliteOverviewLayer(overview)], copies, copyProps), satelliteLayer(),
      ...worldLayers(overlay, copies, copyProps)];
  }

  let frame = null;
  function redraw() {
    frame ??= requestAnimationFrame(() => {
      frame = null;
      deck.setProps({ layers: layers() });
    });
  }

  // While a tool paints, a drag must not also move the map. The right and
  // middle buttons still move it, and two fingers still zoom.
  class PlannerController extends MapController {
    _onPanStart(event) {
      if (event.rightButton || event.middleButton) event.rightButton = false;
      else if (painter.active()) return false;
      return super._onPanStart(event);
    }
  }

  const deck = new Deck({
    parent,
    views: new MapView({ id: 'main', controller: { type: PlannerController, dragRotate: false, keyboard: false,
      doubleClickZoom: false, scrollZoom: { speed: SCROLL_ZOOM_SPEED, smooth: true } } }),
    viewState,
    useDevicePixels: Math.min(window.devicePixelRatio || 1, 2),
    onViewStateChange: ({ viewState: next }) => {
      viewState = clamp(next);
      deck.setProps({ viewState });
      redraw();
      return viewState;
    },
    onAfterRender: () => {
      if (ready || !deck.props.layers.length
        || !deck.props.layers.every(layer => layer.id === 'satellite' || layer.isLoaded)) return;
      ready = true;
      onReady();
    },
    layers: [],
  });

  function nodeAt(cx, cz) {
    const x = wrapX(cx, MAP_BOUNDS[0] / 16, MAP_BOUNDS[2] / 16);
    const id = owner.getId(x, cz) || owner.getId(x + CHUNKS_AROUND, cz) || owner.getId(x - CHUNKS_AROUND, cz);
    return owner.records[id]?.territoryId ?? null;
  }
  function blockAt(event) {
    const bounds = parent.getBoundingClientRect();
    const scale = 2 ** viewState.zoom;
    return [viewState.target[0] + (event.clientX - bounds.left - bounds.width / 2) / scale,
      viewState.target[1] + (event.clientY - bounds.top - bounds.height / 2) / scale];
  }
  const nodeUnder = block => nodeAt(...block.map(value => Math.floor(value / 16)));

  // Every node a brush touches between two points, so fast drags leave no gaps.
  function brushed(from, to, radiusPixels) {
    const radius = radiusPixels / 2 ** viewState.zoom / 16;
    const [x0, z0, x1, z1] = [...from, ...to].map(value => value / 16);
    const stamps = Math.max(1, Math.ceil(Math.hypot(x1 - x0, z1 - z0) / Math.max(0.5, radius / 2)));
    const step = Math.max(1, radius / 12);
    const found = new Set();
    for (let i = 0; i <= stamps; i++) {
      const x = x0 + (x1 - x0) * i / stamps, z = z0 + (z1 - z0) * i / stamps;
      found.add(nodeAt(Math.floor(x), Math.floor(z)));
      for (let dx = -radius; dx <= radius; dx += step) {
        const reach = Math.sqrt(Math.max(0, radius * radius - dx * dx));
        for (let dz = -reach; dz <= reach; dz += step) found.add(nodeAt(Math.floor(x + dx), Math.floor(z + dz)));
      }
    }
    found.delete(null);
    return found;
  }

  const pointers = new Set();
  let stroke = null, press = null;
  parent.addEventListener('pointerdown', event => {
    if (event.pointerType === 'touch') pointers.add(event.pointerId);
    if (pointers.size > 1) {
      // The first finger of a pinch may already have painted something.
      if (stroke) { stroke = null; painter.cancel(); }
      press = null;
      return;
    }
    if (event.button !== 0) return;
    press = { x: event.clientX, y: event.clientY };
    if (!painter.active()) return;
    parent.setPointerCapture(event.pointerId);
    stroke = { pointer: event.pointerId, last: blockAt(event) };
    painter.start(event);
    painter.paint(brushed(stroke.last, stroke.last, painter.radius()));
  }, true);
  parent.addEventListener('pointermove', event => {
    if (stroke?.pointer === event.pointerId) {
      // Browsers join fast movement into one event; the straight line between
      // two events would cut corners.
      const events = event.getCoalescedEvents?.() || [];
      for (const part of events.length ? events : [event]) {
        const next = blockAt(part);
        painter.paint(brushed(stroke.last, next, painter.radius()));
        stroke.last = next;
      }
    }
    if (event.pointerType === 'touch') return;
    const block = blockAt(event);
    onHover(nodeUnder(block), event, [wrapX(block[0], MAP_BOUNDS[0], MAP_BOUNDS[2]), block[1]], stroke !== null);
  }, true);
  const release = event => {
    pointers.delete(event.pointerId);
    if (stroke?.pointer === event.pointerId) {
      stroke = null;
      if (event.type === 'pointercancel') painter.cancel(); else painter.end();
    } else if (event.type === 'pointerup' && press && event.button === 0
        && Math.hypot(event.clientX - press.x, event.clientY - press.y) < 5) onPick(nodeUnder(blockAt(event)), event);
    press = null;
  };
  parent.addEventListener('pointerup', release, true);
  parent.addEventListener('pointercancel', release, true);
  parent.addEventListener('pointerleave', () => { if (!stroke) onHover(null, null, null, false); });
  parent.addEventListener('contextmenu', event => event.preventDefault());

  window.addEventListener('resize', () => {
    const next = window.innerWidth;
    const resized = resizeScreenZoom(viewState, width, next, minimumViewZoom(next, window.innerHeight), VIEW_MAX_ZOOM);
    width = next;
    moveCamera(resized);
  });

  const core = id => territories[id]?.core?.slice(0, 2)
    || (territories[id]?.chunks.length ? [territories[id].chunks[0] * 16 + 8, territories[id].chunks[1] * 16 + 8] : null);
  const outline = ids => {
    const chunks = [];
    for (const id of ids) for (const value of territories[id]?.chunks || []) chunks.push(value);
    return chunkBoundary(chunks);
  };

  // Where a node's core is in the window, on the copy of the world nearest the camera.
  function pixelOf(id) {
    const [x, z] = core(id), scale = 2 ** viewState.zoom, middle = viewState.target[0];
    return [(wrapX(x, middle - WORLD_WIDTH / 2, middle + WORLD_WIDTH / 2) - middle) * scale + window.innerWidth / 2,
      (z - viewState.target[1]) * scale + window.innerHeight / 2];
  }

  return {
    setColor,
    // Each entry is { town, position }; see townDetailLayers and capitalStarsLayer.
    setTowns(next) { towns = next; redraw(); },
    setChanged(ids) { changed = outline(ids); redraw(); },
    setCursor(id) { cursor = id === null ? [] : outline([id]); redraw(); },
    setResources(show) { showResources = show; redraw(); },
    fit(ids) { moveCamera(cameraFor(ids)); },
    zoomBy(step) { moveCamera({ zoom: viewState.zoom + step, zoomX: viewState.zoom + step, zoomY: viewState.zoom + step }); },
    // Moves only when the node is not already in the free area.
    reveal(id) {
      if (!core(id)) return;
      const area = freeArea(), scale = 2 ** viewState.zoom, margin = 40;
      const [x, y] = pixelOf(id);
      if (x > area.x + margin && x < area.x + area.width - margin
        && y > area.y + margin && y < area.y + area.height - margin) return;
      moveCamera({ target: [viewState.target[0] + (x - area.x - area.width / 2) / scale,
        viewState.target[1] + (y - area.y - area.height / 2) / scale, 0] });
    },
    core,
    pixelOf,
  };
}
