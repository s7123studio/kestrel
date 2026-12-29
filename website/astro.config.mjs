import { defineConfig } from 'astro/config';

export default defineConfig({
  site: process.env.ASTRO_SITE || 'https://s7123studio.github.io',
  base: process.env.ASTRO_BASE || '/kestrel',
  output: 'static',
  build: {
    assets: '_assets',
  },
});
