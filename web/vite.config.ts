import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

const backend = "http://127.0.0.1:8080";

export default defineConfig({
  plugins: [react()],
  // Spring Boot serves the finished console from here.
  build: { outDir: "../src/main/resources/static", emptyOutDir: true, assetsInlineLimit: 0 },
  server: { proxy: Object.fromEntries(["/session", "/login", "/logout", "/overview", "/batches"].map((p) => [p, backend])) },
  test: { environment: "jsdom", setupFiles: "src/test-setup.ts" },
});
