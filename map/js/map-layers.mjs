import { IconLayer, ScatterplotLayer, TextLayer } from '@deck.gl/layers';
import capitalStarUrl from '../assets/capital-star.svg';
import { zoomDetailOpacity } from './zoom-opacity.mjs';

// Text and markers that the world map and the town planner draw the same way.
// Map labels retain their serif typeface independently of the interface.
export const MAP_FONT = "'Times New Roman', Times, serif";
const NATION_FONT = 'Cormorant Garamond';
// Large world-space letters magnify the atlas at close zoom. Preserve
// the serif contours in a detailed SDF without changing label layout.
export const NATION_LABEL_FONT = {
  fontFamily: NATION_FONT,
  fontWeight: 600,
  fontSettings: { sdf: true, fontSize: 512, buffer: 16 },
};
export const TERRITORY_BORDER_COLOR = [64, 64, 64, 255];
export const CHUNK_BORDER_COLOR = [192, 192, 192, 255];
export const TOOLTIP_STYLE = {
  background: 'var(--panel)', color: 'var(--ink)',
  border: '1px solid var(--edge)', padding: '10px 12px',
  fontFamily: 'var(--font-family)', fontSize: '13px', lineHeight: '1.5',
  whiteSpace: 'normal', maxWidth: 'min(300px, calc(100vw - 24px))',
};

export const loadMapFonts = () => Promise.all([
  document.fonts.load(`600 100px "${NATION_FONT}"`),
  ...[400, 700].map(weight => document.fonts.load(`${weight} 64px ${MAP_FONT}`)),
]).catch(error => console.warn('Map font:', error));

export function homesLayer(homes) {
  if (!homes.length) return null;
  return new TextLayer({
    id: 'homes',
    data: homes,
    getPosition: (d) => [d.cx * 16 + 8, d.cz * 16 + 8],
    getText: () => 'H',
    getColor: [255, 255, 255, 255],
    // 12 blocks ≈ 75% of the chunk. sizeUnits 'common' makes the H scale
    // with zoom, matching leaflet's 0.8*pxPerChunk font size.
    sizeUnits: 'common',
    getSize: 16 * 0.75,
    getTextAnchor: 'middle',
    getAlignmentBaseline: 'center',
    fontFamily: MAP_FONT,
    fontWeight: 700,
    fontSettings: { sdf: true, fontSize: 64, buffer: 8 },
    characterSet: ['H'],
  });
}

export function capitalStarsLayer(capitals) {
  return new IconLayer({
    id: 'nation-capitals',
    data: capitals,
    getPosition: (d) => d.position,
    getIcon: () => ({ url: capitalStarUrl, width: 32, height: 32,
      anchorX: 16, anchorY: 16 }),
    sizeUnits: 'pixels',
    getSize: 20,
    pickable: false,
  });
}

// Towns in `marked` get a circle; a capital has its star instead.
export function townDetailLayers(towns, capitals, marked = towns) {
  const labels = (id, items, offset, size) => new TextLayer({
    id,
    data: items,
    getPosition: (d) => d.position,
    getText: (d) => d.town.replace(/_/g, ' '),
    getPixelOffset: [offset, 0],
    getTextAnchor: 'start',
    getAlignmentBaseline: 'center',
    sizeUnits: 'pixels',
    getSize: size,
    getColor: [255, 244, 199, 255],
    fontFamily: MAP_FONT,
    characterSet: 'auto',
    // Soften small label edges as they move across pixels during zooming.
    fontSettings: { sdf: true, fontSize: 64, buffer: 8, smoothing: 0.2 },
    outlineWidth: 5,
    outlineColor: [37, 32, 25, 255],
    pickable: false,
  });
  return [
    new ScatterplotLayer({
      id: 'town-circles',
      data: marked,
      getPosition: (d) => d.position,
      radiusUnits: 'pixels',
      getRadius: 4,
      filled: true,
      stroked: true,
      getFillColor: [255, 244, 199, 255],
      getLineColor: [37, 32, 25, 255],
      lineWidthUnits: 'pixels',
      getLineWidth: 1.5,
      pickable: false,
    }),
    labels('town-names', towns, 8, 18),
    labels('capital-names', capitals, 14, 20),
  ];
}

export function nationLabelsLayer(letters, viewZoom) {
  const opacity = 1 - zoomDetailOpacity(viewZoom, -1);
  if (!letters.length || opacity <= 0) return null;
  return new TextLayer({
    id: 'nation-labels',
    data: letters,
    opacity,
    parameters: { depthCompare: 'always', depthWriteEnabled: false },
    getPosition: (d) => d.position,
    getText: (d) => d.text,
    getSize: (d) => d.size,
    sizeUnits: 'common',
    getAngle: (d) => d.angle,
    getColor: [16, 16, 16, 153],
    getTextAnchor: 'middle',
    getAlignmentBaseline: 'center',
    ...NATION_LABEL_FONT,
    characterSet: 'auto',
    outlineWidth: 2,
    outlineColor: [30, 25, 20, 210],
    pickable: false,
  });
}
