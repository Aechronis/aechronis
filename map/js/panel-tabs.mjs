// Tabs inside #panels. Returns the function that opens one of them.
export function setupPanelTabs(panels) {
  const tabs = [...panels.querySelectorAll('[data-panel-tab]')];
  function activate(tab) {
    for (const button of tabs) {
      const active = button === tab;
      button.setAttribute('aria-selected', String(active));
      button.tabIndex = active ? 0 : -1;
      document.getElementById(button.getAttribute('aria-controls')).hidden = !active;
    }
    panels.querySelector('.panel-body').scrollTop = 0;
  }
  for (const tab of tabs) {
    tab.addEventListener('click', () => activate(tab));
    tab.addEventListener('keydown', event => {
      const shown = tabs.filter(button => !button.hidden);
      const index = shown.indexOf(tab);
      let next;
      if (event.key === 'ArrowRight') next = (index + 1) % shown.length;
      else if (event.key === 'ArrowLeft') next = (index + shown.length - 1) % shown.length;
      else if (event.key === 'Home') next = 0;
      else if (event.key === 'End') next = shown.length - 1;
      else return;
      event.preventDefault();
      activate(shown[next]);
      shown[next].focus();
    });
  }
  return activate;
}
