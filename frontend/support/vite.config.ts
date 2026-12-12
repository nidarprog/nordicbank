import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// npm run dev serves the page on 5173 and sends the API calls to the running stack on 3003, which passes them
// on to the support backend. Cookies don't care about the port, so the session from logging in on 3003 works
// here too. secure: false because Node doesn't trust the local CA; this is only for npm run dev.
const stack = { target: 'https://localhost:3003', secure: false }

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': stack,
      '/login': stack,
      '/logout': stack,
    },
  },
})
