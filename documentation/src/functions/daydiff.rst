.. _daydiff:

=======
DAYDIFF
=======

The **DAYDIFF** function calculates the difference, in whole days, between two given dates. The result is
negative when the second date is earlier and does not depend on the time zone of the machine (a change to
or from daylight saving time does not shorten or lengthen a day).


Usage
=====

``daydiff(format, date1, date2) : num``

Examples
========

The following example adds a column ``x`` with the value 2.

.. code-block:: gor

   ... | CALC x daydiff('dd/MM/yyyy', '16/06/2017', '18/06/2017') | ...

