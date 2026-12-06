package com.nabd.hms.exchange.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.util.List;

/** IDC-054: the chain directory's answer. Demographics and the sibling's MRN only; never a clinical field. */
public final class ChainDirectoryDtos {

    private ChainDirectoryDtos() {
    }

    /** dob is absent when the sibling holds the year only. phoneMasked keeps the last four digits. */
    @Schema(name = "ChainDirectoryPerson")
    public record Person(String personRef, String name, LocalDate dob, String sex, String phoneMasked, String siblingFacility, String siblingMrn) {
    }

    @Schema(name = "ChainDirectoryPersons")
    public record Persons(List<Person> items) {
    }
}
