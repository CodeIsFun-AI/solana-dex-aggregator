// Data age in seconds with one decimal place (architecture.md 9.3).

/**
 * Turns a duration in whole milliseconds into seconds with one decimal place,
 * rounded half up. Examples: 2300 is "2.3"; 150 is "0.2"; 250 is "0.3";
 * 1150 is "1.2". The tenths are rounded as whole numbers, so the binary
 * number of the milliseconds never decides the result.
 */
export function dataAgeSeconds(dataAgeMs: number): string {
  const tenths = Math.floor(dataAgeMs / 100) + (dataAgeMs % 100 >= 50 ? 1 : 0)
  return `${String(Math.floor(tenths / 10))}.${String(tenths % 10)}`
}
