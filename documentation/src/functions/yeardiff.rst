.. _yeardiff:

========
YEARDIFF
========

The **YEARDIFF** function calculates the difference, in whole calendar years, between two given dates:
01/01/2000 to 31/12/2003 is 3 years. The result is negative when the second date is earlier and does not
depend on the time zone of the machine.


Usage
=====

``yeardiff(format, date1, date2) : num``

Examples
========

The following example adds a column ``x`` with the value 3.

.. code-block:: gor

   ... | CALC x yeardiff('dd/MM/yyyy', '16/06/2014', '18/06/2017') | ...

