import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';
import tailwindcss from '@tailwindcss/vite';
import { fileURLToPath } from 'node:url';

export default defineConfig({
  // Polish typography: our JSX runtime (src/jsx/) glues one-letter words to
  // the next word. The alias gives it a package-like name, which
  // jsxImportSource requires; tsconfig.app.json maps the same name for types.
  plugins: [react({ jsxImportSource: '@typography/jsx' }), tailwindcss()],
  resolve: {
    alias: {
      '@typography/jsx': fileURLToPath(new URL('./src/jsx', import.meta.url)),
    },
  },
  test: {
    globals: true,
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    css: false,
    exclude: ['e2e/**', 'node_modules/**'],
  },
  server: {
    port: 5174,
    allowedHosts: ['.ngrok-free.app'],
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      '/sitemap.xml': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      '/oauth2': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      '/login/oauth2': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
    },
  },
  build: {
    minify: 'terser',
    terserOptions: {
      compress: {
        drop_console: true,
        drop_debugger: true,
      },
    },
    rollupOptions: {
      output: {
        // Vite 8 bundles with Rolldown, which only accepts the function form of
        // manualChunks. Order matters: @tanstack before the generic react/* match.
        manualChunks: (id) => {
          if (!id.includes('node_modules')) return;
          if (id.includes('@tanstack')) return 'query';
          if (
            id.includes('react-router') ||
            id.includes('react-dom') ||
            id.includes('/react/') ||
            id.includes('scheduler')
          ) {
            return 'vendor';
          }
        },
      },
    },
  },
});
