package com.tempo.app;

import static org.junit.Assert.assertEquals;

import com.tempo.app.export.CsvExport;

import org.junit.Test;

public class CsvExportUnitTest {
    @Test public void plainCellsAreLeftAlone() {
        assertEquals("Essay draft", CsvExport.escape("Essay draft"));
        assertEquals("", CsvExport.escape(null));
    }

    @Test public void commasQuotesAndNewlinesAreQuoted() {
        assertEquals("\"Read, then summarise\"", CsvExport.escape("Read, then summarise"));
        assertEquals("\"The \"\"big\"\" one\"", CsvExport.escape("The \"big\" one"));
        assertEquals("\"line 1\nline 2\"", CsvExport.escape("line 1\nline 2"));
    }

    @Test public void formulasCannotRunInASpreadsheet() {
        assertEquals("'=SUM(A1:A3)", CsvExport.escape("=SUM(A1:A3)"));
        assertEquals("'@cmd", CsvExport.escape("@cmd"));
    }

    /** P3-R18: more formula triggers are neutralised; numbers, BOM-safe text and RFC 4180 quoting still work. */
    @org.junit.Test public void moreFormulaTriggersAreNeutralised() {
        assertEquals("'\t=1+1", CsvExport.escape("\t=1+1"));
        assertEquals("\"'\r=1+1\"", CsvExport.escape("\r=1+1"));
        // leading spaces before a formula, and RFC 4180 quoting of the inner quotes
        assertEquals("\"'  =HYPERLINK(\"\"x\"\")\"", CsvExport.escape("  =HYPERLINK(\"x\")"));
        assertEquals("'\uFF1D1+1", CsvExport.escape("\uFF1D1+1"));
        assertEquals("'-cmd", CsvExport.escape("-cmd"));
        assertEquals("-5", CsvExport.escape("-5"));
        assertEquals("2.5", CsvExport.escape("2.5"));
        assertEquals("中文 笔记", CsvExport.escape("中文 笔记"));
        assertEquals("\"'=A1,B1\"", CsvExport.escape("=A1,B1"));
    }
}
