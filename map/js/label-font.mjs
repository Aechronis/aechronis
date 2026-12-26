import fontUrl from '../css/fonts/CormorantGaramond.woff2?url';

// Workers measure nation labels, so they need the map's label font as well.
export const labelFontReady = (async () => {
  try {
    const font = new FontFace('Cormorant Garamond', `url(${fontUrl})`, { weight: '600' });
    self.fonts.add(await font.load());
  } catch (error) { console.warn('Map worker font:', error); }
})();
