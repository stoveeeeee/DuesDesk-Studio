package com.fraternity.dues;

import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A mocked {@link Store} whose methods that only build on others still work: they use what the test stubs. */
final class StoreMock {
    private StoreMock() {}

    static Store create() {
        Store store = mock(Store.class);
        when(store.getMembersIncludingArchived()).thenAnswer(call -> {
            List<Member> all = new ArrayList<>(store.getMembers());
            all.addAll(store.getArchivedMembers());
            return all;
        });
        doAnswer(StoreMock::runAndSave).when(store).change(any(java.util.Collection.class), any(Runnable.class));
        doAnswer(StoreMock::runAndSave).when(store).change(any(Object.class), any(Runnable.class));
        return store;
    }

    private static Object runAndSave(org.mockito.invocation.InvocationOnMock call) {
        call.<Runnable>getArgument(1).run();
        ((Store) call.getMock()).save();
        return null;
    }
}
