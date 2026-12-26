/**
 * End-to-end encrypted batches, Pool orders and plain batches.
 *
 * <p>{@code client.batches()} and {@code client.async().batches()} begin a batch, and
 * {@link com.trustedrouter.batches.SealedBatchException} is the base of the errors about one that is
 * encrypted.
 */
package com.trustedrouter.batches;
