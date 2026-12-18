package net.neoforged.fabricbridge;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Transplants Fabric transaction calls onto NeoForge transaction stacks. */
final class FabricTransferTransactions {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricTransferTransactions.class);

    private FabricTransferTransactions() {}

    /**
     * {@return a Fabric {@code Transaction} backed by a fresh NeoForge root transaction}
     * <p>Calls arrive from Fabric's {@code Transaction.openOuter()}, which used to start a transaction on
     * Fabric's own thread-local stack.
     */
    static Object openOuter() {
        try {
            return wrapTransaction(openNeoTransaction(null), 0);
        } catch (Throwable t) {
            throw new IllegalStateException("NeoFobric could not open a NeoForge transaction for Fabric's transfer API", t);
        }
    }

    /**
     * {@return a Fabric {@code Transaction} nested inside {@code parent}}
     * <p>Calls arrive from Fabric's {@code Transaction.openNested(context)}; a null parent means "outer",
     * as in Fabric's own implementation.
     */
    static Object openNested(Object parent) {
        if (parent == null) {
            return openOuter();
        }
        if (parent instanceof TransactionHandler handler) {
            try {
                return wrapTransaction(openNeoTransaction(handler.neo), handler.depth + 1);
            } catch (Throwable t) {
                throw new IllegalStateException("NeoFobric could not open a nested NeoForge transaction", t);
            }
        }
        var contextHandler = transactionHandlerOf(parent);
        if (contextHandler != null) {
            try {
                return wrapTransaction(openNeoTransaction(contextHandler.neo), contextHandler.depth + 1);
            } catch (Throwable t) {
                throw new IllegalStateException("NeoFobric could not open a nested NeoForge transaction", t);
            }
        }
        throw new IllegalStateException("NeoFobric cannot nest a transaction under "
                + parent.getClass().getName() + ": every Fabric transfer transaction is a NeoForge transaction here, "
                + "so this context did not come from Fabric's transfer API");
    }

    /**
     * {@return the handler behind a Fabric transaction this bridge handed out, or null}
     * <p>Callers hold the proxy (Fabric's own type), not the handler, so both have to be recognised.
     */
    static TransactionHandler transactionHandlerOf(Object candidate) {
        if (candidate == null || !Proxy.isProxyClass(candidate.getClass())) {
            return null;
        }
        return Proxy.getInvocationHandler(candidate) instanceof TransactionHandler handler ? handler : null;
    }

    static Object currentUnsafe() {
        try {
            var neo = neoTransactionClass().getMethod("getCurrentOpenedTransaction").invoke(null);
            if (neo == null) {
                return null;
            }
            var depth = (int) neoTransactionClass().getMethod("depth").invoke(neo);
            var state = managerState();
            for (var existing : state.stack) {
                // A transaction this bridge opened already has the proxy Fabric expects, at its depth.
                if (existing != null && existing.neo == neo) {
                    return existing.proxy;
                }
            }
            // A NeoForge mod's own transaction. Fabric code has to see it, but it must not enter the
            // Fabric stack: the bridge is not the one that closes it, and a view left in the stack
            // would keep reporting OPEN after the mod's transaction is gone - and the next bridge
            // transaction at that depth would then fail its "is the current transaction" check.
            return wrapForeignTransaction(neo, depth);
        } catch (Throwable t) {
            return null;
        }
    }

    static Object lifecycle() {
        try {
            var state = managerState();
            var current = state.currentDepth < 0 ? null : state.stack.get(state.currentDepth);
            String name;
            if (current == null) {
                var foreign = currentForeignTransaction();
                if (foreign != null) {
                    // A NeoForge-opened transaction is still a transaction on this thread.
                    name = foreign.open ? "OPEN" : "CLOSING";
                } else {
                    name = state.processingRootCommit ? "OUTER_CLOSING" : "NONE";
                }
            } else if (current.open) {
                name = "OPEN";
            } else {
                name = current.depth == 0 ? "OUTER_CLOSING" : "CLOSING";
            }
            return lifecycleConstant(name);
        } catch (Throwable t) {
            return null;
        }
    }

    static Class<?> neoTransactionClass() throws ClassNotFoundException {
        return FabricTransferHooks.load(NEO_TRANSACTION);
    }

    static Class<?> faContextClass() throws ClassNotFoundException {
        return FabricTransferHooks.load(FA_CONTEXT);
    }

    static Object openNeoTransaction(Object parentContext) throws Exception {
        var type = neoTransactionClass();
        if (parentContext == null) {
            return type.getMethod("openRoot").invoke(null);
        }
        return type.getMethod("open", FabricTransferHooks.load(NEO_CONTEXT)).invoke(null, parentContext);
    }

    static Object lifecycleConstant(String name) throws Exception {
        @SuppressWarnings({ "unchecked", "rawtypes" })
        var constant = Enum.valueOf((Class<? extends Enum>) FabricTransferHooks.load(FA_LIFECYCLE), name);
        return constant;
    }

    static ManagerState managerState() {
        return ManagerState.STATES.get();
    }

    static Object enumConstant(String owner, String name) throws Exception {
        @SuppressWarnings({ "unchecked", "rawtypes" })
        var constant = Enum.valueOf((Class<? extends Enum>) FabricTransferHooks.load(owner), name);
        return constant;
    }

    static Object wrapTransaction(Object neo, int depth) throws Exception {
        var state = managerState();
        for (var existing : state.stack) {
            // Same transaction, same context object: Fabric's own manager hands the same instance back for
            // the same depth, and getOpenTransaction(depth) has to answer with it.
            if (existing != null && existing.neo == neo) {
                return existing.proxy;
            }
        }
        var handler = new TransactionHandler(neo, depth, true);
        handler.proxy = Proxy.newProxyInstance(FabricTransferHooks.gameLoader(), new Class<?>[] { FabricTransferHooks.load(FA_TRANSACTION) }, handler);
        while (state.stack.size() <= depth) {
            state.stack.add(null);
        }
        // A transaction opened outside Fabric (by a NeoForge mod, or by this bridge for a simulation) can sit
        // between two of ours, so the whole prefix up to this depth belongs to the current chain.
        state.stack.set(depth, handler);
        state.currentDepth = Math.max(state.currentDepth, depth);
        return handler.proxy;
    }

    /**
     * {@return a Fabric view of a NeoForge transaction this bridge did not open}
     *
     * <p>Kept out of the Fabric stack on purpose: only the mod that opened the transaction closes it, so
     * there is no stack entry to maintain, and putting one there used to leave the manager claiming a
     * transaction was open long after it was gone. The view is cached per transaction so Fabric code
     * that asks twice gets the same proxy and its close callbacks survive.
     */
    static TransactionHandler wrapForeignTransaction(Object neo, int depth) throws Exception {
        var state = managerState();
        var existing = state.foreign.get(neo);
        if (existing != null && existing.open) {
            return existing;
        }
        var handler = new TransactionHandler(neo, depth, false);
        handler.proxy = Proxy.newProxyInstance(FabricTransferHooks.gameLoader(), new Class<?>[] { FabricTransferHooks.load(FA_TRANSACTION) }, handler);
        state.foreign.put(neo, handler);
        return handler;
    }

    static TransactionHandler currentForeignTransaction() {
        try {
            var neo = neoTransactionClass().getMethod("getCurrentOpenedTransaction").invoke(null);
            return neo == null ? null : managerState().foreign.get(neo);
        } catch (Throwable t) {
            return null;
        }
    }

    static Object defaultOrObject(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "NeoFobric transfer " + proxy.getClass().getInterfaces()[0].getSimpleName();
            };
        }
        if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }
        throw new UnsupportedOperationException("NeoFobric transfer bridge does not implement " + method);
    }

    static final class ManagerState {
        static final ThreadLocal<ManagerState> STATES = ThreadLocal.withInitial(ManagerState::new);

        final List<TransactionHandler> stack = new ArrayList<>();
        final List<Object> outerCloseCallbacks = new ArrayList<>();
        /**
         * Views of NeoForge transactions this bridge did not open, keyed by the NeoForge object. They are
         * deliberately outside {@link #stack}: Fabric code may inspect or close them, but their lifetime
         * belongs to the NeoForge mod that opened them.
         */
        final java.util.IdentityHashMap<Object, TransactionHandler> foreign = new java.util.IdentityHashMap<>();
        int currentDepth = -1;
        boolean processingRootCommit;
    }

    /**
     * A Fabric transaction over a NeoForge one. Fabric's close callbacks live here because they are
     * registered against this object, and the NeoForge transaction is committed or aborted alongside them,
     * so both halves of a transfer end the same way.
     */
    static final class TransactionHandler implements InvocationHandler {
        final Object neo;
        final int depth;
        /**
         * Whether this bridge opened the NeoForge transaction. A view of a NeoForge mod's own
         * transaction does not own it and must not touch the Fabric stack when it is closed.
         */
        final boolean managed;
        /** Fabric's {@code CloseCallback}s, run last-registered-first, matching Fabric's own order. */
        final List<Object> closeCallbacks = new ArrayList<>();
        boolean open = true;
        Object proxy;

        TransactionHandler(Object neo, int depth, boolean managed) {
            this.neo = neo;
            this.depth = depth;
            this.managed = managed;
        }

        @Override
        public Object invoke(Object self, Method method, Object[] args) throws Throwable {
            switch (method.getName() + method.getParameterCount()) {
                case "commit0":
                    close(true);
                    return null;
                case "abort0":
                case "close0":
                    if (open) {
                        close(false);
                    }
                    return null;
                case "nestingDepth0":
                    // Fabric counts from 0 for the outermost transaction, and its SnapshotParticipant
                    // indexes its snapshots - and looks up the parent frame - with that number, so this has
                    // to be the NeoForge depth as it stands.
                    return depth;
                case "getOpenTransaction1": {
                    var wanted = (Integer) args[0];
                    var state = managerState();
                    if (wanted < 0 || wanted >= state.stack.size() || state.stack.get(wanted) == null) {
                        throw new IllegalStateException("No open transaction at depth " + wanted);
                    }
                    return state.stack.get(wanted).proxy;
                }
                case "addCloseCallback1":
                    requireOpen();
                    closeCallbacks.add(args[0]);
                    return null;
                case "addOuterCloseCallback1":
                    // Fabric only requires an open transaction on this thread, not an open target: a
                    // storage's participant registers one of these while its own transaction is closing.
                    if (managerState().currentDepth < 0) {
                        throw new IllegalStateException("There is no open transaction on this thread.");
                    }
                    managerState().outerCloseCallbacks.add(args[0]);
                    return null;
                case "openNested0":
                    return wrapTransaction(openNeoTransaction(neo), depth + 1);
                case "getLifecycle0":
                    return lifecycleConstant(open ? "OPEN" : "CLOSING");
                default:
                    return defaultOrObject(self, method, args);
            }
        }

        private void requireOpen() {
            if (!open) {
                throw new IllegalStateException("Transaction operation cannot be applied to a closed or closing transaction.");
            }
        }

        /** Mirrors Fabric's close order: callbacks while closing, then Fabric's stack bookkeeping. */
        private void close(boolean committed) throws Exception {
            requireOpen();
            var state = managerState();
            if (managed
                    && (state.currentDepth != depth || state.stack.size() <= depth || state.stack.get(depth) != this)) {
                throw new IllegalStateException("Transaction is not the current transaction");
            }
            open = false;

            var result = committed ? enumConstant(FA_RESULT, "COMMITTED") : enumConstant(FA_RESULT, "ABORTED");
            RuntimeException failure = null;
            for (var i = closeCallbacks.size() - 1; i >= 0; i--) {
                failure = runCallback(failure, closeCallbacks.get(i), "onClose", 2, proxy, result);
            }
            closeCallbacks.clear();

            // The other half: this is what makes both sides commit or roll back together. The stack
            // bookkeeping has to happen even when the NeoForge commit/close throws, or the manager keeps
            // pointing at a closed transaction and every later lifecycle/open lookup is wrong. A foreign
            // transaction has no stack entry to maintain - it only leaves the view map.
            var type = neoTransactionClass();
            try {
                if (committed) {
                    type.getMethod("commit").invoke(neo);
                } else {
                    type.getMethod("close").invoke(neo);
                }
            } finally {
                if (managed) {
                    state.stack.set(depth, null);
                    state.stack.subList(depth, state.stack.size()).clear();
                    state.currentDepth = depth - 1;
                } else {
                    state.foreign.remove(neo);
                }
            }

            if (depth == 0) {
                state.processingRootCommit = true;
                try {
                    for (var i = state.outerCloseCallbacks.size() - 1; i >= 0; i--) {
                        failure = runCallback(failure, state.outerCloseCallbacks.get(i), "afterOuterClose", 1, result);
                    }
                    state.outerCloseCallbacks.clear();
                } finally {
                    state.processingRootCommit = false;
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        private RuntimeException runCallback(RuntimeException failure, Object callback, String name, int arity,
                Object... args) {
            try {
                // Resolve on the public callback interface, not the callback's own class: callbacks are
                // lambdas or package-private SnapshotParticipant subclasses, and invoking their declared
                // override from this package throws IllegalAccessException - the close callback never ran.
                var owner = "onClose".equals(name) ? FabricTransferHooks.load(FA_CLOSE_CALLBACK) : FabricTransferHooks.load(FA_OUTER_CLOSE_CALLBACK);
                owner.getMethod(name, methodTypes(arity)).invoke(callback, args);
                return failure;
            } catch (InvocationTargetException e) {
                var cause = e.getCause();
                if (failure == null) {
                    return new RuntimeException("Encountered an exception while invoking a transaction close callback.", cause);
                }
                failure.addSuppressed(cause);
                return failure;
            } catch (Throwable t) {
                if (failure == null) {
                    return new RuntimeException("Encountered an exception while invoking a transaction close callback.", t);
                }
                failure.addSuppressed(t);
                return failure;
            }
        }

        private Class<?>[] methodTypes(int arity) {
            try {
                return arity == 1
                        ? new Class<?>[] { FabricTransferHooks.load(FA_RESULT) }
                        : new Class<?>[] { faContextClass(), FabricTransferHooks.load(FA_RESULT) };
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final String FA_TRANSACTION = "net.fabricmc.fabric.api.transfer.v1.transaction.Transaction";

    static final String FA_CONTEXT = "net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext";

    static final String FA_LIFECYCLE = FA_TRANSACTION + "$Lifecycle";

    static final String FA_RESULT = FA_CONTEXT + "$Result";

    static final String FA_CLOSE_CALLBACK = FA_CONTEXT + "$CloseCallback";

    static final String FA_OUTER_CLOSE_CALLBACK = FA_CONTEXT + "$OuterCloseCallback";

    static final String NEO_TRANSACTION = "net.neoforged.neoforge.transfer.transaction.Transaction";

    static final String NEO_CONTEXT = "net.neoforged.neoforge.transfer.transaction.TransactionContext";

}