/// <reference types="vitest" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

const gatewayUrl = process.env.PES_GATEWAY_URL || 'http://127.0.0.1:8080';

export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: [
      {
        find: /^monaco-editor\/esm\/vs\/(.*)$/,
        replacement: path.resolve(__dirname, 'node_modules/monaco-editor/esm/vs/$1')
      }
    ]
  },
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    // Same-origin WebSocket/health routing, mirroring nginx.conf in Docker Compose.
    // `vite preview` inherits this proxy.
    proxy: {
      '/ws': { target: gatewayUrl, ws: true, changeOrigin: false },
      '/health': { target: gatewayUrl }
    }
  },
  test: {
    globals: true,
    environment: 'jsdom',
    setupFiles: ['./src/setupTests.ts'],
    include: ['src/**/*.{test,spec}.{ts,tsx}'],
    server: {
      deps: {
        inline: ['y-monaco']
      }
    }
  }
});
