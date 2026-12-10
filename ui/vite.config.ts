import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// In development the UI calls /api/... on the Vite dev server, which forwards to the Spring app with the
// /api prefix removed: /api/accounts -> http://localhost:8080/accounts. nginx does the same in Docker.
// The browser only ever sees one origin, so the API needs no CORS configuration.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': {
        target: process.env.API_URL ?? 'http://localhost:8080',
        rewrite: (path) => path.replace(/^\/api/, ''),
      },
    },
  },
  // Vitest reads this same file. jsdom is a browser DOM written in JavaScript, so components render
  // in Node without a real browser.
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test/setup.ts'],
    restoreMocks: true,
    unstubGlobals: true,
  },
})
