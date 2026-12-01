import react from "@vitejs/plugin-react";
import { defineConfig, loadEnv } from "vite";

export default defineConfig(({ mode }) => {
  const { DEV_BACKEND_URL = "http://127.0.0.1:8080" } = loadEnv(
    mode,
    process.cwd(),
    "DEV_BACKEND_URL",
  );
  return {
    plugins: [react()],
    server: {
      strictPort: true,
      proxy: {
        "/api": DEV_BACKEND_URL,
        "/actuator/health/readiness": DEV_BACKEND_URL,
      },
    },
  };
});
