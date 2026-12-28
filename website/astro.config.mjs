import { defineConfig } from 'astro/config';

export default defineConfig({
  site: 'https://s7123studio.github.io',
  base: '/kestrel',
  output: 'static',
  build: {
    assets: '_assets',
  },
});
