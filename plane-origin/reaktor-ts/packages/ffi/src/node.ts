// @reaktor/ffi/node — Node.js Tier-3 TCP & Unix Domain Socket RFFI/1 transports.
// Re-exports all portable core symbols from `./index.ts`.

import net from "node:net";
import {
  MultiplexedRffiClient,
  RffiFrameDecoder,
  RffiServerSession,
  type RffiHandlerMap,
} from "./index.ts";

export * from "./index.ts";

/**
 * Tier-3 Multiplexed Binary RFFI/1 TCP/UDS Client — wire-compatible bit-for-bit with
 * Kotlin `NetRpcServer` and C++23 `rffi_net_server_start`.
 */
export class TcpRffiClient extends MultiplexedRffiClient {
  private constructor(socket: net.Socket) {
    super(
      (frame) => socket.write(frame),
      () => socket.destroy(),
    );
    socket.setNoDelay(true);
    const decoder = new RffiFrameDecoder();
    socket.on("data", (chunk: Buffer) => {
      try {
        decoder.feed(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength), (f) => this.onFrame(f));
      } catch (err) {
        this.onError(err instanceof Error ? err : new Error(String(err)));
        socket.destroy();
      }
    });
    socket.on("error", (err) => this.onError(err));
    socket.on("close", () => this.onError(new Error("RFFI connection closed")));
  }

  static connect(host: string, port: number): Promise<TcpRffiClient> {
    return new Promise((resolve, reject) => {
      const sock = net.createConnection({ host, port }, () => resolve(new TcpRffiClient(sock)));
      sock.once("error", reject);
    });
  }

  static connectUnix(socketPath: string): Promise<TcpRffiClient> {
    return new Promise((resolve, reject) => {
      const sock = net.createConnection({ path: socketPath }, () => resolve(new TcpRffiClient(sock)));
      sock.once("error", reject);
    });
  }
}

/**
 * Tier-3 Multiplexed Binary RFFI/1 TCP/UDS Server — callable from Kotlin `NetRpcLink` and C++23 `rffi_net_call`.
 */
export class TcpRffiServer {
  private server: net.Server;
  boundPort = 0;

  constructor(handlers: RffiHandlerMap) {
    this.server = net.createServer((sock) => {
      sock.setNoDelay(true);
      const decoder = new RffiFrameDecoder();
      const session = new RffiServerSession(handlers, (frame) => {
        if (!sock.destroyed && sock.writable) sock.write(frame);
      });
      sock.on("data", (chunk: Buffer) => {
        try {
          decoder.feed(new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength), (f) => session.handleFrame(f));
        } catch {
          session.close();
          sock.destroy();
        }
      });
      sock.on("error", () => {
        session.close();
        sock.destroy();
      });
      sock.on("close", () => {
        session.close();
      });
    });
  }

  listen(port = 0, host = "127.0.0.1"): Promise<number> {
    return new Promise((resolve, reject) => {
      this.server.once("error", reject);
      this.server.listen(port, host, () => {
        const addr = this.server.address();
        this.boundPort = typeof addr === "object" && addr ? addr.port : port;
        resolve(this.boundPort);
      });
    });
  }

  close(): Promise<void> {
    return new Promise((resolve) => this.server.close(() => resolve()));
  }
}
