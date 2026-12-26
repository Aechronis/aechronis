function title(name) {
  return String(name).replace(/[_-]/g, ' ').replace(/\b\w/g, c => c.toUpperCase());
}

export function territoryResourceKeys(territory, definitions = {}) {
  return [...new Set(territory?.nodes || [])].filter(key => {
    const node = definitions[key];
    // Tier, warzone and wasteland nodes describe rules rather than deposits.
    return node && ['income', 'ore'].some(field =>
      Object.values(node[field] || {}).some(amount => Number(amount) > 0));
  });
}

// Plain values, so pages can choose between markup and text nodes.
export function resourceDetails(keys, definitions = {}) {
  const number = value => Number(Number(value).toFixed(4)).toString();
  const rows = (amounts, format) => Object.entries(amounts || {})
    .filter(([, value]) => Number(value) > 0).map(([item, value]) => [title(item), format(value)]);
  return keys.filter(key => definitions[key]).map(key => ({
    name: key === 'potatos' ? 'Potatoes' : title(key),
    sections: [
      ['Base income / hour', rows(definitions[key].income, number)],
      ['Base ore drop chance', rows(definitions[key].ore, value => `${number(Number(value) * 100)}%`)],
    ].filter(([, entries]) => entries.length),
  }));
}

export function resourceTooltip(keys, definitions = {}) {
  const escape = value => String(value).replace(/[&<>"']/g, c =>
    ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  return resourceDetails(keys, definitions).map(({ name, sections }) =>
    `<div class="resource-tooltip-resource"><strong class="resource-tooltip-name">${escape(name)}</strong>`
      + sections.map(([heading, entries]) =>
        `<section class="resource-tooltip-section"><div class="resource-tooltip-heading">${heading}</div><dl>${entries.map(([item, value]) =>
          `<dt>${escape(item)}</dt><dd>${value}</dd>`).join('')}</dl></section>`).join('')
      + '</div>').join('');
}

export function buildTerritoryResources(world) {
  return Object.entries(world?.territories || {}).flatMap(([id, territory]) => {
    const position = territory.core?.slice(0, 2)
      || (territory.chunks?.length >= 2
        ? territory.chunks.slice(0, 2).map(n => n * 16 + 8) : null);
    if (!position || !position.every(Number.isFinite)) return [];
    const keys = territoryResourceKeys(territory, world.nodes);
    const icons = [...new Set(keys.map(key => world.nodes[key].icon).filter(Boolean))];
    return icons.map((icon, i) => ({ id, position, icon, offset: i - (icons.length - 1) / 2,
      tooltip: resourceTooltip(keys.filter(key => world.nodes[key].icon === icon), world.nodes),
    }));
  });
}

export const resourceIconUrl = icon => `nodes/resources/${encodeURIComponent(icon)}.png`;
