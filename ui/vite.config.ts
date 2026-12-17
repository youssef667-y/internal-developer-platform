import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// In development the UI calls /api/... on its own origin and Vite forwards it to the control
// plane, the same shape as production (CloudFront: / to S3, /api/* to the ALB). No CORS, and no
// API URL in the build. The proxy adds no X-Forwarded-* headers, so the control plane's dev mode
// accepts these requests as local.
export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/api': {
        target: process.env.API_URL ?? 'http://localhost:8080',
        rewrite: (path) => path.replace(/^\/api/, ''),
      },
    },
  },
})
