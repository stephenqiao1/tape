# data/

Downloaded market data lands here. **Nothing in this directory is committed** —
`.gitignore` keeps only this file and `.gitkeep`.

Rules:

- Raw vendor files are immutable once written. Never edit a capture in place; if
  a file is wrong, re-download it and note the reason in `docs/`.
- Anything a test depends on is not "data" — it is a **golden file**, and it
  lives in `services/engine/src/test/resources/golden/`, committed, small, and
  reviewed. See `AGENTS.md`.
- Keep the layout `data/<venue>/<symbol>/<yyyy-mm-dd>/`.
