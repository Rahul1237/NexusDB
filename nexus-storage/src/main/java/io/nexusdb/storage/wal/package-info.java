/**
 * Redo log. Records stay in a process buffer until a force. Recovery redoes the committed prefix.
 */
package io.nexusdb.storage.wal;
