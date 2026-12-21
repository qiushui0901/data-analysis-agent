import {
  createGlass,
  createSpring,
  renderLensMap,
  engine,
  DEFAULTS,
  toast,
  refreshSurfaces,
  refreshBackdrops,
} from './components.js';

window.LiquidGlass = {
  createGlass,
  createSpring,
  renderLensMap,
  engine,
  DEFAULTS,
  toast,
  refreshSurfaces,
  refreshBackdrops,
};

document.documentElement.dataset.lgEngine = engine;
