package fr.polytech.polyopenstack.api.resources;

import io.fabric8.kubernetes.api.model.Quantity;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** Quantities as they are shown in quota messages. */
public final class Amounts {

    private Amounts() {
    }

    /** {@code 813694976} bytes as {@code 776Mi}, rounded up. */
    public static String mebibytes(BigDecimal bytes) {
        return bytes.divide(BigDecimal.valueOf(1024L * 1024L), 0, RoundingMode.CEILING).toPlainString() + "Mi";
    }

    public static Quantity millicores(BigDecimal cores) {
        return new Quantity(cores.multiply(BigDecimal.valueOf(1000)).setScale(0, RoundingMode.CEILING)
                .toPlainString() + "m");
    }
}
