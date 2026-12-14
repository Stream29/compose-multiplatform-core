// ComposeWebSemanticsCompatibilityTest runs 11-12 sequential 100ms real-clock
// debounce cycles alongside Skia raster frames, which can exceed Mocha's 2000ms default.
config.client = config.client || {};
config.client.mocha = Object.assign({}, config.client.mocha, {
    timeout: 30000,
});
