import { defineConfig } from '@playwright/test'

// QA acceptance tests (technical-standards.md 10).
// Build tests run Gradle in throwaway clones, so they run one at a time.
export default defineConfig({
  testDir: './tests',
  // QA's Vitest sources live in tests/<topic>/qa-tests/ and are copied into a clone by a spec;
  // they are not Playwright tests.
  testMatch: '**/*.spec.ts',
  workers: 1,
  fullyParallel: false,
  timeout: 20 * 60 * 1000,
  reporter: [['list']],
})
