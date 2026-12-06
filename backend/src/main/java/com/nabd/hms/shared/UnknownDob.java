package com.nabd.hms.shared;

import java.time.LocalDate;

/** PHL-033: counter (walk-in pharmacy) customers are stored with this placeholder date of birth; their age is unknown, never 126. */
public final class UnknownDob {
    public static final LocalDate VALUE = LocalDate.of(1900, 1, 1);

    private UnknownDob() {
    }

    public static boolean is(LocalDate dob) {
        return VALUE.equals(dob);
    }
}
