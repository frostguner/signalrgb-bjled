// Mock of "@SignalRGB/udp" for the Govee add-on web test.
// Records every datagram sent through the mock socket on window.__udpPackets.

window.__udpPackets = window.__udpPackets || [];

class MockSocket {
	constructor() {
		this.handlers = {};
	}

	on(evt, cb) {
		(this.handlers[evt] = this.handlers[evt] || []).push(cb);
	}

	bind() {}

	connect() {
		// Fire "connection" synchronously so UdpSocketServer.onConnection()
		// runs and the plugin sees the control socket as connected.
		(this.handlers["connection"] || []).slice().forEach((cb) => cb());
	}

	send(packet) {
		window.__udpPackets.push(String(packet));
		return String(packet).length;
	}

	write() {}

	close() {}

	disconnect() {}

	address() {
		return { port: 0 };
	}

	remoteAddress() {
		return "127.0.0.1";
	}
}

export default { createSocket: () => new MockSocket() };
