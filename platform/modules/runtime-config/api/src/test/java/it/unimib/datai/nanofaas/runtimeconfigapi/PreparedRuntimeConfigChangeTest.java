package it.unimib.datai.nanofaas.runtimeconfigapi;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PreparedRuntimeConfigChangeTest {

    @Test
    void preparationDoesNotActivateUntilCommitAndCloseDoesNotUndoCommit() {
        AtomicTestExtension extension = new AtomicTestExtension();
        PreparedRuntimeConfigChange change = extension.prepare(Map.of("limit", 8));

        assertEquals(Map.of("limit", 8), change.snapshotAfterCommit());
        assertEquals(Map.of("limit", 2), extension.snapshot());
        change.commit();
        change.close();

        assertTrue(extension.committed);
        assertEquals(Map.of("limit", 8), extension.snapshot());
    }

    private static final class AtomicTestExtension implements PreparedRuntimeConfigExtension {
        private Map<String, Object> active = Map.of("limit", 2);
        private boolean committed;

        @Override public String namespace() { return "test"; }
        @Override public Map<String, Object> snapshot() { return active; }
        @Override public java.util.List<String> validate(Map<String, Object> patch) { return java.util.List.of(); }
        @Override public void apply(Map<String, Object> patch) { active = Map.copyOf(patch); }
        @Override public void restore(Map<String, Object> snapshot) { active = Map.copyOf(snapshot); }

        @Override
        public PreparedRuntimeConfigChange prepare(Map<String, Object> patch) {
            Map<String, Object> prepared = Map.copyOf(patch);
            return new PreparedRuntimeConfigChange() {
                @Override public Map<String, Object> snapshotAfterCommit() { return prepared; }
                @Override public void commit() { active = prepared; committed = true; }
                @Override public void close() { /* Committed changes stay active. */ }
            };
        }
    }
}
