// ComposeWebSemanticsCompatibilityTest runs sequential real-clock debounce cycles
// and WebGlRecoveryTest runs real 5s watchdog / 5-round WebGL recovery cycles.
config.client = config.client || {};
config.client.mocha = Object.assign({}, config.client.mocha, {
    timeout: 60000,
});
