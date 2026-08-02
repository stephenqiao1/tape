/// <reference types="vite/client" />

// Vite's ambient types declare the side-effect module shapes for `.css` and friends. Needed
// because `noUncheckedSideEffectImports` is on: without it, `import './app.css'` is an
// unresolved module rather than a stylesheet.
