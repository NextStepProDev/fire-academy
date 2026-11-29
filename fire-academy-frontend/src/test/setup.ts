import '@testing-library/jest-dom/vitest'

// jsdom implements no Element.scrollTo. TimeScrollPicker positions its columns with it on mount, so
// any test that reveals a clock would throw before asserting anything. A no-op is the honest stub:
// scroll position IS the value there, and jsdom has no layout to compute one from.
if (!Element.prototype.scrollTo) {
  Element.prototype.scrollTo = () => {}
}
