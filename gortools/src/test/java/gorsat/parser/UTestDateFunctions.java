/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package gorsat.parser;

import gorsat.TestUtils;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.TimeZone;

import static java.time.temporal.ChronoUnit.SECONDS;

public class UTestDateFunctions {
    private long adjustedEpochTime;
    @Before
    public void setupTest() {
        long epochTime = 1497571200000L;

        // Adjust epoch time to the system's time zone
        adjustedEpochTime = epochTime - TimeZone.getDefault().getOffset(epochTime);
    }
    @Test
    public void testDateNoArgs() {
        LocalDateTime before = LocalDateTime.now().truncatedTo(SECONDS);
        String dateString = TestUtils.getCalculated("date()");
        LocalDateTime then = LocalDateTime.parse(dateString, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        LocalDateTime now = LocalDateTime.now();

        Assert.assertTrue(then.compareTo(before) >= 0);
        Assert.assertTrue(then.compareTo(LocalDateTime.now()) <= 0);
    }

    @Test
    public void testDate() {
        String before = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));
        String dateString = TestUtils.getCalculated("date('dd/MM/yyyy')");
        String after = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy"));

        // Guard against the test failing if it is run just around midnight
        Assert.assertTrue(after.equals(dateString) || before.equals(dateString));
    }

    @Test
    public void testEdateDefaultFormat() {
        String dateString = TestUtils.getCalculated("edate(" + adjustedEpochTime + ")");
        Assert.assertEquals("2017-06-16 00:00:00", dateString);
    }

    @Test
    public void testEdateGivenFormat() {
        String dateString = TestUtils.getCalculated("edate("+ adjustedEpochTime +", 'dd/MM/yyyy')");
        Assert.assertEquals("16/06/2017", dateString);
    }

    @Test
    public void testEpoch() {
        String epochAsString = TestUtils.getCalculated("epoch()");
        long epoch = Long.parseLong(epochAsString);
        long now = new Date().getTime();
        long d = now - epoch;
        Assert.assertTrue(d < 1000);
    }

    @Test
    public void testEpochGivenTimeAndFormat() {
        String epochAsString = TestUtils.getCalculated("epoch('16/06/2017','dd/MM/yyyy')");
        long epoch = Long.parseLong(epochAsString);
        Assert.assertEquals(adjustedEpochTime, epoch);
    }

    @Test
    public void testDaydiffSameDate() {
        String result = TestUtils.getCalculated("daydiff('dd/MM/yyyy', '16/06/2017', '16/06/2017')");
        Assert.assertEquals("0", result);
    }

    @Test
    public void testDaydiffFirstDateEarlier() {
        String result = TestUtils.getCalculated("daydiff('dd/MM/yyyy', '16/06/2017', '18/06/2017')");
        Assert.assertEquals("2", result);
    }

    @Test
    public void testDaydiffFirstDateLater() {
        String result = TestUtils.getCalculated("daydiff('dd/MM/yyyy', '23/06/2017', '18/06/2017')");
        Assert.assertEquals("-5", result);
    }

    @Test
    public void testMonthdiffSameDate() {
        String result = TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '16/06/2017', '16/06/2017')");
        Assert.assertEquals("0", result);
    }

    @Test
    public void testMonthdiffFirstDateEarlier() {
        String result = TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '16/04/2017', '18/06/2017')");
        Assert.assertEquals("2", result);
    }

    @Test
    public void testMonthdiffFirstDateLater() {
        String result = TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '23/11/2017', '18/06/2017')");
        Assert.assertEquals("-5", result);
    }

    @Test
    public void testYeardiffSameDate() {
        String result = TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '16/06/2017', '16/06/2017')");
        Assert.assertEquals("0", result);
    }

    @Test
    public void testYeardiffFirstDateEarlier() {
        String result = TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '16/06/2015', '18/06/2017')");
        Assert.assertEquals("2", result);
    }

    @Test
    public void testYeardiffFirstDateLater() {
        String result = TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '23/06/2022', '18/06/2017')");
        Assert.assertEquals("-5", result);
    }

    @Test
    public void testMonthdiffCountsCalendarMonths() {
        // January and February 2017 are 59 days, but two calendar months.
        Assert.assertEquals("2", TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '01/01/2017', '01/03/2017')"));
        Assert.assertEquals("-2", TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '01/03/2017', '01/01/2017')"));
        Assert.assertEquals("0", TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '31/01/2017', '28/02/2017')"));
    }

    @Test
    public void testYeardiffCountsWholeYears() {
        // One day short of four years, 1460 days because 2000 is a leap year.
        Assert.assertEquals("3", TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '01/01/2000', '31/12/2003')"));
        Assert.assertEquals("4", TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '01/01/2000', '01/01/2004')"));
    }

    @Test
    public void testDaydiffCountsWholeDaysOfADateTime() {
        Assert.assertEquals("1", TestUtils.getCalculated("daydiff('yyyy-MM-dd HH:mm', '2017-06-16 12:00', '2017-06-18 11:00')"));
        Assert.assertEquals("2", TestUtils.getCalculated("daydiff('yyyy-MM-dd HH:mm', '2017-06-16 12:00', '2017-06-18 12:00')"));
    }

    @Test
    public void testDateDiffsDoNotDependOnTheTimeZone() {
        TimeZone original = TimeZone.getDefault();
        try {
            // Daylight saving time starts in New York on 12 March 2017.
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            Assert.assertEquals("31", TestUtils.getCalculated("daydiff('dd/MM/yyyy', '01/03/2017', '01/04/2017')"));
            Assert.assertEquals("1", TestUtils.getCalculated("monthdiff('dd/MM/yyyy', '01/03/2017', '01/04/2017')"));
            Assert.assertEquals("-31", TestUtils.getCalculated("daydiff('dd/MM/yyyy', '01/04/2017', '01/03/2017')"));
            Assert.assertEquals("1", TestUtils.getCalculated("yeardiff('dd/MM/yyyy', '01/04/2016', '01/04/2017')"));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    public void testAddYears() {
        String result = TestUtils.getCalculated("addyears('dd/MM/yyyy', '18/06/2017', 5)");
        Assert.assertEquals("18/06/2022", result);
    }

    @Test
    public void testAddMonths() {
        String result = TestUtils.getCalculated("addmonths('dd/MM/yyyy', '18/06/2017', 5)");
        Assert.assertEquals("18/11/2017", result);
    }

    @Test
    public void testAddDays() {
        String result = TestUtils.getCalculated("adddays('dd/MM/yyyy', '18/06/2017', 5)");
        Assert.assertEquals("23/06/2017", result);
    }

    @Test
    public void testYear() {
        String result = TestUtils.getCalculated("year('dd/MM/yyyy', '18/06/2017')");
        Assert.assertEquals("2017", result);
    }

    @Test
    public void testMonth() {
        String result = TestUtils.getCalculated("month('dd/MM/yyyy', '18/06/2017')");
        Assert.assertEquals("6", result);
    }

    @Test
    public void testDayOfWeek() {
        String result = TestUtils.getCalculated("dayofweek('dd/MM/yyyy', '14/01/2021')");
        Assert.assertEquals("4", result);
    }

    @Test
    public void testDayOfMonth() {
        String result = TestUtils.getCalculated("dayofmonth('dd/MM/yyyy', '14/01/2021')");
        Assert.assertEquals("14", result);
    }

    @Test
    public void testDayOfYear() {
        String result = TestUtils.getCalculated("dayofyear('dd/MM/yyyy', '14/01/2021')");
        Assert.assertEquals("14", result);
    }
}
