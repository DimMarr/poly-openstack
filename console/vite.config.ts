import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// In development the API runs locally (./mvnw quarkus:dev -pl api): proxy REST and WebSocket.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
})
