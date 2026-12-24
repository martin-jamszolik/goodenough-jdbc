/*
 * Copyright (c) 2023 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */

package org.viablespark.persistence.performance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loopback TCP proxy that makes a local database behave like a remote one and counts round trips.
 * Bytes from the server are delivered one simulated round-trip time late, so a client that sends
 * again after receiving an answer starts a new trip, while pipelined requests share one. Messages
 * the server never answers, such as closing a statement, cost nothing.
 */
final class LatencyProxy implements AutoCloseable {

  private record Chunk(byte[] bytes, long deliverAt) {}

  private final ServerSocket listener;
  private final long roundTripNanos;
  private final AtomicInteger trips = new AtomicInteger();

  LatencyProxy(String host, int port, int roundTripMillis) throws IOException {
    this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    this.roundTripNanos = TimeUnit.MILLISECONDS.toNanos(roundTripMillis);
    daemon(
        () -> {
          while (!listener.isClosed()) {
            forward(listener.accept(), new Socket(host, port));
          }
        });
  }

  int port() {
    return listener.getLocalPort();
  }

  int trips() {
    return trips.get();
  }

  private void forward(Socket client, Socket server) throws IOException {
    client.setTcpNoDelay(true);
    server.setTcpNoDelay(true);
    AtomicBoolean answered = new AtomicBoolean(true);
    AtomicBoolean waiting = new AtomicBoolean();
    BlockingQueue<Chunk> delayed = new LinkedBlockingQueue<>();
    daemon(
        () -> {
          OutputStream out = server.getOutputStream();
          for (byte[] bytes = read(client); bytes.length > 0; bytes = read(client)) {
            if (answered.getAndSet(false)) {
              waiting.set(true);
            }
            out.write(bytes);
          }
          server.close();
        });
    daemon(
        () -> {
          for (byte[] bytes = read(server); bytes.length > 0; bytes = read(server)) {
            if (waiting.getAndSet(false)) {
              trips.incrementAndGet();
            }
            delayed.add(new Chunk(bytes, System.nanoTime() + roundTripNanos));
          }
          delayed.add(new Chunk(new byte[0], System.nanoTime()));
        });
    daemon(
        () -> {
          OutputStream out = client.getOutputStream();
          for (Chunk chunk = delayed.take(); chunk.bytes().length > 0; chunk = delayed.take()) {
            TimeUnit.NANOSECONDS.sleep(chunk.deliverAt() - System.nanoTime());
            answered.set(true);
            out.write(chunk.bytes());
          }
          client.close();
        });
  }

  private static byte[] read(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    byte[] buffer = new byte[65536];
    int length = in.read(buffer);
    return length < 0 ? new byte[0] : Arrays.copyOf(buffer, length);
  }

  private static void daemon(Task task) {
    Thread thread =
        new Thread(
            () -> {
              try {
                task.run();
              } catch (IOException | InterruptedException closed) {
                Thread.currentThread().interrupt();
              }
            });
    thread.setDaemon(true);
    thread.start();
  }

  @Override
  public void close() throws IOException {
    listener.close();
  }

  private interface Task {
    void run() throws IOException, InterruptedException;
  }
}
