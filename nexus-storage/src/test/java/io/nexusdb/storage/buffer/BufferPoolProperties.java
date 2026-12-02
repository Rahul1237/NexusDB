package io.nexusdb.storage.buffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.nexusdb.storage.page.PageStore;
import io.nexusdb.storage.page.PageType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class BufferPoolProperties {

    @Property(tries = 40)
    void matchesAnLruOracle(@ForAll("scripts") List<Op> script) throws IOException {
        Path directory = Files.createTempDirectory("nexus-buffer");
        try (PageStore store = PageStore.create(directory)) {
            int[] ids = new int[4];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = store.allocate(PageType.LEAF).pageId();
            }
            try (BufferPool pool = new BufferPool(store, 2, page -> { })) {
                Model model = new Model(2);
                for (Op op : script) {
                    apply(pool, model, ids, op);
                }
            }
        } finally {
            delete(directory);
        }
    }

    @Provide
    public Arbitrary<List<Op>> scripts() {
        Arbitrary<Op> operation = Combinators.combine(
                        Arbitraries.of(Kind.values()),
                        Arbitraries.integers().between(0, 3))
                .as(Op::new);
        return operation.list().ofMaxSize(30);
    }

    private static void apply(BufferPool pool, Model model, int[] ids, Op op) {
        int pageId = ids[op.index()];
        RuntimeException poolFailure = null;
        RuntimeException modelFailure = null;
        try {
            switch (op.kind()) {
                case PIN -> pool.pin(pageId);
                case UNPIN -> pool.unpin(pageId);
                case DIRTY -> pool.markDirty(pageId);
            }
        } catch (RuntimeException failure) {
            poolFailure = failure;
        }
        try {
            switch (op.kind()) {
                case PIN -> model.pin(pageId);
                case UNPIN -> model.unpin(pageId);
                case DIRTY -> model.markDirty(pageId);
            }
        } catch (RuntimeException failure) {
            modelFailure = failure;
        }
        if (poolFailure == null && modelFailure == null) {
            assertEquals(model.unpinnedFromOldest(), pool.unpinnedFromOldest());
            for (int id : ids) {
                assertEquals(model.pinCount(id), pool.pinCount(id), "pin count " + id);
                assertEquals(model.isDirty(id), pool.isDirty(id), "dirty " + id);
                assertEquals(model.isResident(id), pool.isResident(id), "resident " + id);
            }
            assertTrue(pool.residentCount() <= pool.capacity());
        } else {
            assertNotNull(poolFailure);
            assertNotNull(modelFailure);
            assertEquals(modelFailure.getClass(), poolFailure.getClass());
        }
    }

    private static void delete(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }
    }

    private enum Kind {
        PIN,
        UNPIN,
        DIRTY
    }

    private record Op(Kind kind, int index) {
    }

    private static final class Model {
        private final int capacity;
        private final Map<Integer, Integer> pinCounts = new HashMap<>();
        private final Set<Integer> resident = new HashSet<>();
        private final Set<Integer> dirty = new HashSet<>();
        private final ArrayDeque<Integer> unpinned = new ArrayDeque<>();

        private Model(int capacity) {
            this.capacity = capacity;
        }

        private void pin(int pageId) {
            if (resident.contains(pageId)) {
                int pins = pinCounts.get(pageId);
                if (pins == 0 && !unpinned.remove(pageId)) {
                    throw new IllegalStateException("unpinned list lost page " + pageId);
                }
                pinCounts.put(pageId, pins + 1);
                return;
            }
            if (resident.size() == capacity) {
                if (unpinned.isEmpty()) {
                    throw new PoolExhaustedException("all " + capacity + " frames are pinned");
                }
                int victim = unpinned.removeFirst();
                resident.remove(victim);
                pinCounts.remove(victim);
                dirty.remove(victim);
            }
            resident.add(pageId);
            pinCounts.put(pageId, 1);
        }

        private void unpin(int pageId) {
            int pins = pinCounts.getOrDefault(pageId, 0);
            if (pins <= 0) {
                throw new IllegalArgumentException("page " + pageId + " is not pinned");
            }
            pins--;
            pinCounts.put(pageId, pins);
            if (pins == 0) {
                unpinned.addLast(pageId);
            }
        }

        private void markDirty(int pageId) {
            if (pinCounts.getOrDefault(pageId, 0) <= 0) {
                throw new IllegalArgumentException("page " + pageId + " is not pinned");
            }
            dirty.add(pageId);
        }

        private int pinCount(int pageId) {
            return pinCounts.getOrDefault(pageId, 0);
        }

        private boolean isDirty(int pageId) {
            return dirty.contains(pageId);
        }

        private boolean isResident(int pageId) {
            return resident.contains(pageId);
        }

        private List<Integer> unpinnedFromOldest() {
            return List.copyOf(unpinned);
        }
    }
}
