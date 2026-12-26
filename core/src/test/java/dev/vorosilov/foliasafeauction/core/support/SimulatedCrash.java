package dev.vorosilov.foliasafeauction.core.support;

/** Thrown by the fake inventory where the real server process would have died. */
public final class SimulatedCrash extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public SimulatedCrash(String where) {
        super("simulated crash: " + where);
    }
}
