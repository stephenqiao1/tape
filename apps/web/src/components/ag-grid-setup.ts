import {
  AllCommunityModule,
  colorSchemeDark,
  ModuleRegistry,
  themeQuartz,
} from 'ag-grid-community';

/**
 * AG Grid needs its modules registered once per process before any grid is created.
 *
 * Imported for side effect by every grid component. Registering twice is harmless — the registry
 * de-duplicates — but forgetting it entirely makes the grid throw at construction rather than
 * degrade, so it is centralised here instead of repeated.
 */
ModuleRegistry.registerModules([AllCommunityModule]);

/**
 * The Theming API rather than a CSS import.
 *
 * v33 moved themes from stylesheets to JavaScript objects; importing `ag-grid.css` is the legacy
 * path, and mixing the two produces a grid with no styling at all.
 *
 * Quartz with the dark colour scheme and nothing else. Not polish: the grid defaults to light,
 * and a white ladder inside a dark shell is not an unstyled grid but a wrong-looking one — and
 * it washes out the red and green that are the only colours here carrying meaning. Those two
 * live in `app.css`, next to the rules that decide them.
 */
export const gridTheme = themeQuartz.withPart(colorSchemeDark);
