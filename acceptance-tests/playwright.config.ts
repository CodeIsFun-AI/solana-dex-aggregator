import { defineConfig } from '@playwright/test'

// QA acceptance tests (technical-standards.md 10).
// Build tests run Gradle in throwaway clones, so they run one at a time.
export default defineConfig({
  testDir: './tests',
  workers: 1,
  fullyParallel: false,
  timeout: 20 * 60 * 1000,
  reporter: [['list']],
})
