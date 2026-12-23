.. _monthdiff:

=========
MONTHDIFF
=========

The **MONTHDIFF** function calculates the difference, in whole calendar months, between two given dates:
01/01/2017 to 01/03/2017 is 2 months. The result is negative when the second date is earlier and does not
depend on the time zone of the machine.


Usage
=====

``monthdiff(format, date1, date2) : num``

See :ref:`date` for a description of the date format.

Examples
========

The following example adds a column ``x`` with the value 2.

.. code-block:: gor

   ... | CALC x monthdiff('dd/MM/yyyy', '16/06/2017', '18/08/2017') | ...

