.. _chisquare:

=========
CHISQUARE
=========

The **CHISQUARE** function returns the cumulative chi-squared distribution: the area under the left hand tail (from 0 to x)
of the chi-squared probability density function with the given degrees of freedom. The upper tail, i.e. the p-value of a
chi-squared test statistic, is given by **CHISQUARECOMPL** (also called **CHI2**).

Usage
=====

``CHISQUARE(degreesOfFreedom, x) : float``

Example
=======

The example query adds a calculated column with the probability that a chi-squared variable with 1 degree of freedom
is at most 4.2.

.. code-block:: gor

   gorrow chr1,1,1 | CALC test chisquare(1,4.2)


.. code-block:: bash

   chrom    bpStart bpStop test
   chr1     1       1      0.9595760206630913
