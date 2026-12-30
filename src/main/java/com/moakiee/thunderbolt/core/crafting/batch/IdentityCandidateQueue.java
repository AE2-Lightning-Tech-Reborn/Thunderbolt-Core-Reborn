package com.moakiee.thunderbolt.core.crafting.batch;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.NoSuchElementException;

/** Identity-based candidate queue with O(1) removal and success affinity. */
final class IdentityCandidateQueue<T> implements Iterable<T> {
    // Candidate membership is stable until the provider revision changes. A rejection only
    // unlinks the node for this tick, so retries never remove and reinsert identity-map keys.
    private final IdentityHashMap<T, Node<T>> nodes = new IdentityHashMap<>();
    private IdentityHashMap<T, Boolean> blockedOutsiders;
    private ArrayList<Node<T>> blockedNodes;
    private Node<T> head;
    private Node<T> tail;
    private Node<T> preferred;

    IdentityCandidateQueue(Iterable<? extends T> candidates) {
        for (var candidate : candidates) {
            if (candidate == null || nodes.containsKey(candidate)) continue;
            var node = new Node<>(candidate);
            nodes.put(candidate, node);
            if (tail == null) {
                head = tail = node;
            } else {
                tail.next = node;
                node.previous = tail;
                tail = node;
            }
        }
    }

    void block(T candidate) {
        var node = nodes.get(candidate);
        if (node == null) {
            // A reported failure outside this snapshot must never become a candidate.
            if (blockedOutsiders == null) blockedOutsiders = new IdentityHashMap<>();
            blockedOutsiders.put(candidate, Boolean.TRUE);
            return;
        }
        if (!node.isActive()) return;
        if (blockedNodes == null) blockedNodes = new ArrayList<>();
        blockedNodes.add(node);
        if (node.previous != null) node.previous.next = node.next;
        else head = node.next;
        if (node.next != null) node.next.previous = node.previous;
        else tail = node.previous;
        // Keep next intact so in-flight iterators can walk past removed nodes.
        node.previous = node;
        if (preferred == node) preferred = null;
    }

    void markSuccess(T candidate) {
        var node = nodes.get(candidate);
        if (node != null && node.isActive()) preferred = node;
    }

    boolean isBlocked(T candidate) {
        if (blockedCount() == 0) return false;
        var node = nodes.get(candidate);
        return node != null ? !node.isActive()
                : blockedOutsiders != null && blockedOutsiders.containsKey(candidate);
    }

    int activeCount() {
        return nodes.size() - blockedNodeCount();
    }

    private int blockedNodeCount() {
        return blockedNodes == null ? 0 : blockedNodes.size();
    }

    int blockedCount() {
        return blockedNodeCount() + (blockedOutsiders == null ? 0 : blockedOutsiders.size());
    }

    /** Re-enable only last tick's rejected candidates in rejection order. */
    void restoreBlocked() {
        if (blockedOutsiders != null && !blockedOutsiders.isEmpty()) blockedOutsiders.clear();
        if (blockedNodes == null || blockedNodes.isEmpty()) return;
        for (var node : blockedNodes) {
            node.previous = tail;
            node.next = null;
            if (tail == null) head = node;
            else tail.next = node;
            tail = node;
        }
        blockedNodes.clear();
    }

    @Override
    public Iterator<T> iterator() {
        return new Iterator<>() {
            private final Node<T> preferredFirst = preferred;
            private boolean preferredVisited;
            private Node<T> cursor = head;
            private T next;

            @Override
            public boolean hasNext() {
                while (next == null) {
                    if (!preferredVisited) {
                        preferredVisited = true;
                        if (preferredFirst != null && preferredFirst.isActive()) {
                            next = preferredFirst.value;
                            break;
                        }
                    }
                    if (cursor == null) break;
                    var node = cursor;
                    cursor = cursor.next;
                    if (node != preferredFirst && node.isActive()) {
                        next = node.value;
                    }
                }
                return next != null;
            }

            @Override
            public T next() {
                if (!hasNext()) throw new NoSuchElementException();
                var result = next;
                next = null;
                return result;
            }
        };
    }

    private static final class Node<T> {
        private final T value;
        private Node<T> previous;
        private Node<T> next;

        private Node(T value) {
            this.value = value;
        }

        private boolean isActive() {
            return previous != this;
        }
    }
}
