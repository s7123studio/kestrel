import { defineConfig } from 'astro/config';

export default defineConfig({
  site: 'https://kestrel-linux.github.io',
  output: 'static',
  build: {
    assets: '_assets',
  },
});
