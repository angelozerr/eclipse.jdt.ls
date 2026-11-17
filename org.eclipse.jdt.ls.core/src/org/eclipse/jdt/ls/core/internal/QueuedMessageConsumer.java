/*******************************************************************************
 * Copyright (c) 2024 Red Hat Inc. and others.
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Red Hat Inc. - initial API and implementation
 *******************************************************************************/
package org.eclipse.jdt.ls.core.internal;

import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;

import org.eclipse.lsp4j.jsonrpc.MessageConsumer;
import org.eclipse.lsp4j.jsonrpc.messages.Message;

/**
 * A {@link MessageConsumer} that decouples producers from the underlying
 * (synchronized) stream writer via an unbounded queue and a dedicated writer
 * thread.
 *
 * <p>The original {@code StreamMessageConsumer} serializes all outgoing LSP
 * messages through a single {@code synchronized} block. When many threads
 * complete work simultaneously (e.g. after JDT's {@code waitForIndex()}
 * unblocks all pending requests at once), they pile up on that lock and stall
 * each other. This class eliminates that contention: callers return from
 * {@link #consume} immediately after enqueuing the message; a single
 * background writer thread drains the queue sequentially.</p>
 *
 * <p>If the underlying stream fails, the writer thread stops and the
 * {@code failed} flag is set so that subsequent {@link #consume} calls are
 * silently dropped rather than growing the queue unboundedly.</p>
 */
public final class QueuedMessageConsumer implements MessageConsumer {

	// Poison pill: an empty Optional signals the writer thread to stop.
	private static final Optional<Message> STOP = Optional.empty();

	private final MessageConsumer delegate;
	private final LinkedBlockingQueue<Optional<Message>> queue = new LinkedBlockingQueue<>();
	private final Thread writer;
	private volatile boolean failed = false;

	public QueuedMessageConsumer(MessageConsumer delegate) {
		this.delegate = delegate;
		this.writer = new Thread(this::drain, "lsp-message-writer");
		this.writer.setDaemon(true);
		this.writer.start();
	}

	@Override
	public void consume(Message message) {
		if (!failed) {
			queue.offer(Optional.of(message));
		}
	}

	/**
	 * Signals the writer thread to drain remaining messages and stop.
	 * Returns without waiting for the thread to finish.
	 */
	public void shutdown() {
		queue.offer(STOP);
	}

	private void drain() {
		while (true) {
			try {
				Optional<Message> item = queue.take();
				if (item == STOP) {
					break;
				}
				delegate.consume(item.get());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			} catch (Exception e) {
				JavaLanguageServerPlugin.logException("LSP message write failed; stopping writer thread", e);
				failed = true;
				break;
			}
		}
	}
}
