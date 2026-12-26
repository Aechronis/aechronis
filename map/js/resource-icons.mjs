import { IconLayer } from '@deck.gl/layers';
import { resourceIconUrl } from './territory-resources.mjs';

// Icons appear once their image has decoded; `redraw` then asks for new layers.
export class ResourceIcons {
  constructor(redraw) {
    this.redraw = redraw;
    this.icons = new Map();
  }

  layers(resources, viewZoom) {
    const items = resources.filter(d => {
      if (!this.icons.has(d.icon)) {
        this.icons.set(d.icon, null);
        const image = new Image();
        image.src = resourceIconUrl(d.icon);
        image.decode().then(() => {
          this.icons.set(d.icon, {
            id: d.icon, url: image.src,
            width: image.naturalWidth, height: image.naturalHeight,
          });
          this.redraw();
        }).catch(error => console.warn(`Resource icon ${d.icon}:`, error));
      }
      return this.icons.get(d.icon) !== null;
    });
    const iconSize = Math.max(6, Math.min(28, 96 * 2 ** viewZoom));
    return [
      new IconLayer({
        id: 'resource-icons',
        data: items,
        getPosition: d => d.position,
        getIcon: d => this.icons.get(d.icon),
        getPixelOffset: d => [d.offset * (iconSize + 2), 0],
        updateTriggers: { getPixelOffset: iconSize },
        sizeUnits: 'common',
        getSize: 96,
        sizeMinPixels: 6,
        sizeMaxPixels: 28,
        textureParameters: { magFilter: 'nearest', minFilter: 'nearest' },
        pickable: true,
      }),
    ];
  }
}
