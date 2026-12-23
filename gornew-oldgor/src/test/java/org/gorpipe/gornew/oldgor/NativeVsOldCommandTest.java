package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Every native command against its old gorpipe original, run through the adapters on the same
 * data and row model, and against old gorpipe itself.
 *
 * The adapter route is what {@code --as-old} gives: the query's native step is planned as the old
 * command. All three must answer the same; where they do not, that is either a native command
 * that differs from old gorpipe or an adapter that does.
 */
public class NativeVsOldCommandTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow", "line");

    /** A query per native command, and the command it is about. */
    private static final String[][] QUERIES = {
            {"top", "gor in.gor | top 7"},
            {"where", "gor in.gor | where Num > 2"},
            {"where", "gor in.gor | where Word = 'apple' or Frac > 1"},
            // Expressions gornew does not evaluate as old gorpipe does run on old gorpipe: other
            // functions, ~, '+' joining text, and a column an old CALC made, read as the number
            // old gorpipe infers it to be.
            {"calc", "gor in.gor | calc x Num*2 | where x > 5"},
            {"calc", "gor in.gor | calc x float(Num) | where x > 3 | calc y x*2"},
            {"calc", "gor in.gor | calc x if(Num='',0,int(Num)) | calc y x+1"},
            {"calc", "gor in.gor | calc x Word + '_' + Num"},
            {"calc", "gor in.gor | calc x left(Word,2) | calc y len(x)"},
            {"calc", "gor in.gor | calc x substr(Word,0,4) | calc y substr(x,0,2)"},
            {"where", "gor in.gor | where Word in ('apple','banana')"},
            {"where", "gor in.gor | where Word ~ 'a*'"},
            {"where", "gor in.gor | where not(Word = 'apple')"},
            // IF, IN and NOT, with empty cells read as old gorpipe reads them.
            {"calc", "gor in.gor | calc x if(Num > 2, Num, 0)"},
            {"calc", "gor in.gor | calc x if(Frac > 1, Frac, Num) + 1"},
            {"calc", "gor in.gor | calc x if(Word in ('apple','x'), upper(Word), Word)"},
            {"calc", "gor in.gor | calc x if(not(Num = 0) or Word = 'x', 1, 2.5)"},
            {"calc", "gor in.gor | calc x if(Word = 'apple', 1, 0) * if(Num > 3, 2, 3) | where x > 0"},
            {"calc", "gor in.gor | calc x if(len(Word) > 4, substr(Word,0,3), 'short')"},
            {"calc", "gor in.gor | calc x if(Num > 0, Word, 'none') | where x in ('apple','none')"},
            {"where", "gor in.gor | where not(Word in ('apple','')) and Num > 0"},
            {"where", "gor in.gor | where if(Frac > 1, Frac, 0) < 1.5"},
            // Every number in an expression is read as the expression's type: an empty Num is NaN
            // in a double, and whole numbers in a long are multiplied as longs. Negation of 0.0 is
            // -0.0.
            {"calc", "gor in.gor | calc x (Num + 1) / 2"},
            {"where", "gor in.gor | where Num + 1 > 0.5"},
            {"calc", "gor in.gor | calc x Num * 1000000000 + 3000000000"},
            {"where", "gor in.gor | where Num * 1000000000 > 3000000000"},
            {"calc", "gor in.gor | calc x if(Num > 0, Num, 1) + 0.5"},
            {"calc", "gor in.gor | calc x -Frac"},
            {"calc", "gor in.gor | calc x -Num / 2"},
            {"calc", "gor in.gor | calc x if(Num > 0, -1, 0)"},
            // FLOAT and INT: of a number worked out as a double (an empty Num is NaN) or a long;
            // of text parsed, behind a guard where the text may not be a number.
            {"calc", "gor in.gor | calc x float(Num) + float(Frac)"},
            {"calc", "gor in.gor | calc x int(Frac * 10) + int(Num)"},
            {"calc", "gor in.gor | calc x float(Num + 1)"},
            {"calc", "gor in.gor | calc x if(isfloat(Word), float(Word), -1)"},
            {"calc", "gor in.gor | calc x float(Word, 0.5)"},
            {"calc", "gor in.gor | calc t if(Num > 2, '1e3', Word) | calc x if(isfloat(t), float(t), 0) | calc y if(isint(t), 1, int('-2.5'))"},
            {"calc", "gor in.gor | calc t if(Num > 2, '7.9', '-2.5') | calc x int(t)"},
            {"where", "gor in.gor | where isfloat(Word) and float(Word) > 1 or Num > 3"},
            {"where", "gor in.gor | where not(isint(Word)) and int(Frac * 3) > 1"},
            // FORM of a number worked out as a double; LIKE, RLIKE and ~ of text.
            {"calc", "gor in.gor | calc x form(Frac, 6, 3) | calc y form(Num, 4, 1) | calc z gform(Num / 7, 8, 2)"},
            {"calc", "gor in.gor | calc x eform(Frac * 1000, 12, 3) + '|' + form(Num, -5, 0)"},
            {"where", "gor in.gor | where Word like '*an*' or Word ~ 'X' or Word rlike 'ch.*y'"},
            {"calc", "gor in.gor | calc x if(Word like '?????', 'five', 'other')"},
            {"where", "gor in.gor | where not(Word like '') and Word ~ '*E*'"},
            // REPLACE, CONTAINS, LISTADD and LISTHASANY of text; quoted LISTHASANY items whole.
            {"calc", "gor in.gor | calc x replace(Word, 'a', 'AA') | calc y listadd(x, Word, ';')"},
            {"calc", "gor in.gor | calc l listadd(Word, 'pear') | calc x if(listhasany(l, 'PEAR,x'), 1, 0) | calc y if(listhasany(l, 'apple', 'Pear'), 1, 0)"},
            {"where", "gor in.gor | where contains(Word, 'AN') or listhasany(Word, 'cherry')"},
            // TRIM, LEFT, RIGHT, POSOF, MD5 and DECODE of text; MIN and MAX of two numbers, an empty
            // cell 0 in a whole number and NaN in a double, or of two texts; ROUND of a number.
            {"calc", "gor in.gor | calc t ' ' + Word + ' ' | calc a trim(t) | calc b left(Word, 3) | calc c right(Word, 2) | calc d posof(Word, 'an') | calc e md5(Word)"},
            {"calc", "gor in.gor | calc a decode(Word, 'apple, A ,banana,B') | calc b decode(Word, 'x,1,none')"},
            {"calc", "gor in.gor | calc a min(Num, 3) | calc b max(Frac, Num) | calc c max(Word, 'b') | calc d min(Pos, 2.5) | calc e round(Frac * 1.5) | calc f round(Num)"},
            {"where", "gor in.gor | where max(Num, 1) > 3 or left(Word, 1) = 'c'"},
            // LISTFILTER of a list's items and places, split by a comma, by each character, and
            // with empty items between and after.
            {"calc", "gor in.gor | calc l listadd(Word, ',a,,b,') | calc x listfilter(l, 'x != \"\" and i > 1') | calc y listfilter(Word, 'x in (\"a\",\"n\") or i = 1', '')"},
            {"where", "gor in.gor | where listfilter(Word, 'upper(x) = \"A\"', '') != ''"},
            // REPLACE: #rc the column replaced, read as text, so on a column of numbers it is old
            // gorpipe's; values from the row as it came in, so columns can swap; one expression
            // for all columns or one each; Chrom and Pos left out.
            {"replace", "gor in.gor | replace Word upper(#rc) | replace Pos,Word listfilter(#rc, 'i = 1', '')"},
            {"replace", "gor in.gor | replace Word,Num Num,Word | replace Frac Frac * 2 | where Word > 1"},
            {"replace", "gor in.gor | replace Num #rc | calc x Num"},
            {"select", "gor in.gor | select Chrom,Pos,Word"},
            {"select", "gor in.gor | select Chrom,Pos,Frac,Num"},
            // Sources old gorpipe reads: dictionaries, several files, and GOR and NOR options.
            {"source", "gor halves.gord"},
            {"source", "gor halves.gord | where Num > 2"},
            {"source", "gor -s Src halves.gord | group chrom -count -gc Src"},
            {"source", "gor -f B halves.gord"},
            {"source", "gor -ff tags.txt halves.gord"},
            {"source", "gor -fs -f A,Z halves.gord"},
            {"source", "gor -p chr2 halves.gord"},
            {"source", "gor -s Src h1.gor h2.gor"},
            {"source", "nor nohead.tsv"},
            {"source", "nor nohead.tsv | select col2"},
            {"source", "nor -h nohead.tsv | where V = 2"},
            {"source", "nor -h nohead.tsv | group -gc Word -count"},
            {"source", "nor words.tsv | group -gc Word -sum -ic Score"},
            // A nested query handed to a command old gorpipe runs.
            {"join", "gor in.gor | join -snpseg <(gor in.gor | where Num > 2 | calc stop pos+5)"},
            {"inset", "gor in.gor | inset -c Word <(nor words.tsv | where Score > 1)"},
            {"map", "gor in.gor | map -c Word -m x <(nor -h nohead.tsv)"},
            // Run on old gorpipe: SELECT's options.
            {"select", "gor in.gor | select Chrom,Pos,Word,Num -s"},
            {"select", "gor in.gor | select Chrom,Pos,Word -sort"},
            {"select", "gor in.gor | select Chrom,Pos,Word -t"},
            {"select", "gor in.gor | select Chrom,Pos,Word -append | where Num > 1"},
            {"calc", "gor in.gor | calc X Num*2"},
            {"calc", "gor in.gor | calc X,Y Num*2,upper(Word)"},
            {"calcifmissing", "gor in.gor | calcifmissing X,word Num*2,'a'"},
            {"calcifmissing", "gor in.gor | calcifmissing Word 'a' | where Num > 1"},
            // One column of several left to old gorpipe once the types show '+' joins text.
            {"calc", "gor in.gor | calc X,Y Num*2,Word + '_' + Num"},
            {"calcifmissing", "gor in.gor | calcifmissing Word,Y,Z 'a',Word + '_' + Num,Frac*2"},
            {"throwif", "gor in.gor | throwif Num > 1000"},
            {"throwif", "gor in.gor | throwif -m 'too big' Frac > 1000 or Word = 'zzz' | select Chrom,Pos,Word"},
            {"hide", "nor -h nohead.tsv | hide V"},
            {"tryhide", "nor -h nohead.tsv | tryhide V,Nope"},
            {"calc", "gor in.gor | calc X Num*2 | where X > 4"},
            {"sort", "gor in.gor | sort genome -c Word"},
            {"sort", "gor in.gor | sort 100 -c Num:n"},
            {"group", "gor in.gor | group 100 -count"},
            {"group", "gor in.gor | group chrom -sum -ic Num"},
            // Text aggregates count an empty cell as the empty string; numbers pass it over.
            {"group", "gor in.gor | group 100 -gc Word -sc Num -lis"},
            {"group", "gor in.gor | group 100 -gc Word -set -dis -sc Num,Frac"},
            {"group", "gor in.gor | group 100 -gc Word -min -max -sc Frac"},
            {"group", "gor in.gor | group 100 -gc Word -lis -set -ic Num"},
            {"group", "gor in.gor | group chrom -gc Frac -lis -fc Num"},
            {"group", "gor in.gor | group chrom -gc Word -lis -set -fc Frac"},
            {"group", "gor in.gor | group 100 -gc Word -lis -sc Num -len 12"},
            // Run on old gorpipe: -ordered and -steps.
            {"group", "gor in.gor | group 100 -gc Word -count -ordered"},
            {"group", "gor in.gor | group 30 -gc Word -count -steps 3"},
            {"atmax", "gor in.gor | atmax 100 Num"},
            {"atmin", "gor in.gor | atmin 100 Num"},
            {"atmax", "gor in.gor | atmax 100 Num -last"}, {"atmin", "gor in.gor | atmin 100 Num -last"},
            {"atmax", "gor in.gor | atmax 100 Word -s"}, {"atmin", "gor in.gor | atmin 100 Word -s -last"},
            {"atmax", "gor in.gor | atmax chrom Num"}, {"atmin", "gor in.gor | atmin genome Frac"},
            {"atmax", "gor in.gor | atmax 30 Num -gc Word"}, {"atmin", "gor in.gor | atmin 1000 Frac -gc Word,Num"},
            {"atmax", "gor in.gor | atmax genome Num -gc Word -last"},
            // Not native: old commands whose columns read are described, so pruned around.
            {"rank", "gor in.gor | rank 1000 Num | select Chrom,Pos,rank_Num"},
            {"rank", "gor in.gor | rank chrom Frac -gc Word -o asc | select Chrom,Pos,rank_Frac"},
            {"granno", "gor in.gor | granno chrom -sum -ic Num -gc Word | select Chrom,Pos,Frac,Sum_Num"},
            {"granno", "gor in.gor | granno genome -max -fc Frac | select Chrom,Pos,Max_Frac"},
            {"rank", "gor in.gor | rank 30 Num -gc Word"},
            {"rank", "gor in.gor | rank 100 Frac -rmax 2 | select Chrom,Pos,rank_Frac"},
            {"granno", "gor in.gor | granno 30 -count -gc Word"},
            {"granno", "gor in.gor | granno 30 -range -sum -ic Num | select Chrom,Pos,Sum_Num"},
            {"rank", "gor in.gor | rank 30 Num -q -z -c"},
            {"first", "gor in.gor | first 7 | select Chrom,Pos,Num"},
            {"first", "gor in.gor | first"},
            {"first", "gor in.gor | first 0"},
            {"first", "gor in.gor | where Num > 2 | first 3"},
            {"first", "nor in.gor | first 2"},
            {"first", "pgor in.gor | first 2"},
            {"colsplit", "gor in.gor | colsplit Frac 2 F -s . | select Chrom,Pos,F_1,F_2"},
            {"colsplit", "gor list.gor | colsplit List 3 L -o -m NA"},
            {"map", "gor in.gor | map -c Word words.tsv -m none | select Chrom,Pos,Score"},
            {"map", "gor in.gor | map -c Word words.tsv -m none"},
            {"map", "gor in.gor | map -c Word words.tsv | select Chrom,Pos,Kind"},
            {"map", "gor in.gor | map -c Word -n Kind words.tsv -not -m q"},
            {"multimap", "gor in.gor | multimap -c Word words.tsv | select Chrom,Pos,Score"},
            {"inset", "gor in.gor | inset -c Word words.tsv | select Chrom,Pos,Num"},
            {"inset", "gor in.gor | inset -c Word words.tsv -not | select Chrom,Pos"},
            {"inset", "gor in.gor | inset -c Word words.tsv -b | select Chrom,Pos,inSet"},
            {"split", "gor list.gor | split List | select Chrom,Pos,List"},
            {"split", "gor list.gor | split List"},
            // One column: items trimmed, a cell of one item left as it is. Several: a row is split
            // only if its text holds the separator as written, short lists padded with -e.
            {"split", "gor lists.gor | split A"},
            {"split", "gor lists.gor | split A,B"},
            {"split", "gor lists.gor | split A,B -e NA"},
            {"split", "gor lists.gor | split C,A -e NA"},
            {"split", "gor lists.gor | split A,B -s ' '"},
            {"split", "gor lists.gor | split A -s '\\s*,\\s*'"},
            {"split", "gor lists.gor | split A -s '[,;]'"},
            {"split", "gor lists.gor | split A,B -s '[,;]'"},
            {"split", "gor lists.gor | split B -s ';' | where B = 'q'"},
            {"split", "gor lists.gor | split A | calc n len(A) | where n > 1"},
            {"split", "pgor lists.gor | split B -s ';'"},
            // A split column of numbers is read as the number old gorpipe infers it to be.
            {"split", "gor lists.gor | split D | where D > 5"},
            {"split", "gor lists.gor | split D | calc x D*2 | group chrom -sum -ic D"},
            {"split", "gor lists.gor | split D | atmax 100 D"},
            {"split", "gor lists.gor | split D | sort 100 -c D:n"},
            {"split", "gor lists.gor | split D | granno chrom -sum -ic D"},
            // A column inferred to be a number is split as old gorpipe splits the text it read.
            {"split", "gor in.gor | split Num -s 1"},
            {"split", "gor in.gor | split Frac -s 0"},
            {"split", "gor in.gor | split Num,Frac -s 1 -e NA"},
            // Rows that are not the lines they were read as: a filter's view, a projection, a
            // split's own output.
            {"split", "gor lists.gor | where Pos > 10 | split A,B -e NA"},
            {"split", "gor lists.gor | where Pos > 10 | split A"},
            {"split", "gor lists.gor | calc x 1 | split A"},
            {"split", "gor lists.gor | select Chrom,Pos,B,A | split A,B"},
            {"split", "gor lists.gor | split A | split B -s ';'"},
            {"map", "gor in.gor | map -c Word words.tsv -m none -e"},
            // MAP of a text file runs natively: a short line passed over, an empty key, values of
            // a key on two lines joined, -cis, -n, two key columns, a file with no header, and an
            // added column read as a number after it.
            {"map", "gor in.gor | map -c Word -m NA lookup.tsv"},
            {"map", "gor in.gor | map -c Word lookup.tsv"},
            {"map", "gor in.gor | map -c Word -cis -m 'n a' lookup.tsv"},
            {"map", "gor in.gor | map -c Word -n Num2 -m NA lookup.tsv"},
            {"map", "gor in.gor | map -c Word -h -m NA lookup.tsv"},
            {"map", "gor in.gor | map -c Chrom,Word -m NA pair.tsv"},
            {"map", "gor in.gor | map -c Word -m NA nh.txt"},
            {"map", "gor in.gor | map -c Word -m NA enc.tsv"},
            // MULTIMAP is MAP with a row for each line of a key, in the file's order.
            {"multimap", "gor in.gor | multimap -c Word -m NA lookup.tsv"},
            {"multimap", "gor in.gor | multimap -c Word lookup.tsv"},
            {"multimap", "gor in.gor | multimap -c Word -cis -m 'n a' lookup.tsv"},
            {"multimap", "gor in.gor | multimap -c Word -n Num2 -m NA lookup.tsv"},
            {"multimap", "gor in.gor | multimap -c Chrom,Word -m NA pair.tsv"},
            {"multimap", "gor in.gor | multimap -c Word -m NA nh.txt"},
            // GROUP passes over a cell old gorpipe reads no number from: NA, a list, NaN, text.
            {"group", "gor nn.gor | group chrom -gc G -min -max -avg -sum -med -std -ic V"},
            {"group", "gor nn.gor | group chrom -gc G -count -dis -set -lis -fc V"},
            {"group", "gor nn.gor | group genome -sum -fc V"},
            {"select", "gor bad.gor | select Chrom,Pos,W"},
            {"group", "gor bad.gor | group chrom -gc W -count"},
            {"distinct", "gor in.gor | merge in.gor | distinct"},
            {"distinct", "gor in.gor | select Chrom,Pos | merge <(gor in.gor | select Chrom,Pos) | distinct"},
            {"distinct", "gor in.gor | merge in.gor | calc X Frac*0 | select Chrom,Pos,X | distinct"},
            {"distinct", "gor bad.gor | merge bad.gor | distinct"},
            {"distinct", "gor nn.gor | merge nn.gor | select Chrom,Pos,G | distinct"},
            {"distinct", "nor in.gor | select Word | distinct"},
            {"distinct", "nor bad.tsv | distinct"},
            // CSVSEL: a position whose rows are all in unselected buckets gives a row of unknowns
            // only without -gc; a bucket's last row in a group is the one read; groups in the
            // order of their -gc cells joined as text; -hide leaves unknowns in; -u is taken as
            // written; tags selected twice are output twice, #deleted# ones not at all; a
            // compressed values cell is inflated; -vcf runs on old gorpipe.
            {"csvsel", "gor hor.gor | csvsel -vs 1 buckets.tsv select.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Ref,Alt -vs 2 buckets.tsv select.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Alt,Ref -vs 1 -u '' buckets.tsv selrep.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Alt -vs 3 -u 7 bucknh.tsv selnh.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Ref,Alt -vs 1 -tag PN -hide 1,0 buckets.tsv select.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Ref -vs 1 -u 3 -tag PN -hide 3 buckets.tsv select.tsv"},
            {"csvsel", "gor hors.gor | csvsel -gc Ref -s , buckets.tsv select.tsv"},
            {"csvsel", "gor hors.gor | csvsel -s ',' -tag X buckets.tsv select.tsv"},
            {"csvsel", "gor hor.gor | csvsel -gc Ref -vs 1 buckets.tsv <(nor select.tsv | where PN != 'T6')"},
            {"csvsel", "gor hor.gor | csvsel -gc Ref -vs 1 -nopar buckets.tsv select.tsv | where values > 200"},
            {"csvsel", "gor hor.gor | csvsel -vs 1 -tag PN buckets.tsv select.tsv | where value > 1 | calc x value + 1"},
            {"csvsel", "gor hor.gor | csvsel -vs 1 -vcf buckets.tsv select.tsv"},
            {"csvsel", "gor hor.gor | calc af if(Alt = 'C', 0.0000001, if(Pos = 200, 123456789012.5, 1.0 / 3)) "
                    + "| csvsel -gc af -vs 1 buckets.tsv select.tsv"},
            {"rownum", "nor bad.tsv | rownum"},
            {"rownum", "gor in.gor | rownum"},
            {"rownum", "gor in.gor | rownum -gc Word | where rownum > 1"},
            {"rownum", "gor in.gor | where Num > 2 | rownum -gc Word,Num"},
            {"rownum", "nor in.gor | rownum -gc Word"},
            {"granno", "gor in.gor | granno 3 -count -cdist -min -med -max -dis -set -lis -avg -std -sum -ic Num"},
            {"granno", "gor in.gor | granno chrom -gc Word -min -med -max -dis -set -lis -avg -std -sum -fc Frac"},
            {"granno", "gor in.gor | granno genome -min -med -max -set -lis -dis -sc Word -len 12 -s ';'"},
            {"granno", "gor nn.gor | granno chrom -gc G -count -min -med -max -dis -set -lis -avg -std -sum -ic V"},
            {"granno", "gor nn.gor | granno genome -min -max -avg -fc V | where avg_V > 0"},
            {"map", "gor in.gor | map -c Word -m NA num.tsv | group chrom -sum -ic Len"},
            {"map", "gor in.gor | map -c Word -m 0 num.tsv | where Len > 4"},
            {"map", "gor in.gor | map -c Word -m 0 num.tsv | calc y Len*2"},
            {"map", "gor in.gor | map -c Word -m 0 num.tsv | group chrom -sum -ic Len"},
            {"map", "gor in.gor | map -c Word -m 0 num.tsv | atmax 100 Len"},
            {"map", "gor in.gor | map -c Word -m 0 num.tsv | sort 100 -c Len:n"},
            {"map", "gor in.gor | map -c Num -m NA numkey.tsv"},
            {"map", "gor in.gor | map -c Word,Word -m NA lookup.tsv"},
            {"map", "create #l# = nor lookup.tsv; gor in.gor | map -c Word -m NA [#l#]"},
            {"map", "pgor in.gor | map -c Word -m NA lookup.tsv"},
            {"map", "gor in.gor | map -c Word -n Score words.tsv -b | select Chrom,Pos,Score"},
            {"inset", "gor in.gor | inset -c Word words.tsv -b -not -e"},
            {"inset", "gor in.gor | inset -c Word words.tsv -e | select Chrom,Pos,Word"},
            {"inset", "gor in.gor | inset -c Word lookup.tsv"},
            {"inset", "gor in.gor | inset -c Word set.tsv"},
            {"inset", "gor in.gor | inset -c Word set.tsv -b"},
            {"inset", "gor in.gor | inset -c Word setnh.txt"},
            {"inset", "gor in.gor | inset -c Word setnh.txt -b -not"},
            {"inset", "gor in.gor | inset -c Word lookup.tsv -not"},
            {"inset", "gor in.gor | inset -c Word lookup.tsv -cis"},
            {"inset", "gor in.gor | inset -c Word lookup.tsv -b -not -cis | where inSet = 1"},
            {"inset", "gor in.gor | inset -c Word words.tsv -b | inset -c Word lookup.tsv -b | calc s inSet + inSetx"},
            {"inset", "gor in.gor | inset -c Chrom,Word pair.tsv"},
            {"inset", "gor in.gor | inset -c Word nh.txt -b"},
            {"inset", "gor in.gor | inset -c Word -h lookup.tsv"},
            {"inset", "gor in.gor | inset -c Num numkey.tsv"},
            {"inset", "pgor in.gor | inset -c Word lookup.tsv -not"},
            {"rank", "gor in.gor | rank genome Frac -gc Word -o desc -q -c"},
            {"granno", "gor in.gor | granno 30 -count -cdist -sum -avg -max -min -ic Num -fc Frac"},
            {"granno", "gor in.gor | granno 30 -ordered -count -sum -ic Num -gc Word"},
            {"granno", "gor in.gor | granno chrom -dis -set -lis -sc Word"},
            {"atmax", "gor in.gor | atmax chrom Word -s -gc #5"},
            {"atmax", "gor at.gor | atmax 1000 Txt -s"}, {"atmin", "gor at.gor | atmin chrom Val -last"},
            {"atmax", "gor in.gor | atmax 100 Num -gc Word | select Chrom,Pos,Num"},
            {"atmax", "gor in.gor | atmax 100 Num -ordered"},
            // Ties, empty cells first and later in a bin, text that is not a number.
            {"atmax", "gor at.gor | atmax 1000 Val"},
            {"atmin", "gor at.gor | atmin 1000 Val"},
            // Text compared as text, which gornew hands to old gorpipe.
            {"atmax", "gor at.gor | atmax 1000 Txt -s"},
            {"atmin", "gor at.gor | atmin 1000 -s Txt"},
            {"atmax", "gor at.gor | atmax chrom Val"}, {"atmax", "gor at.gor | atmax 1000 Val -last"},
            {"merge", "gor in.gor | merge other.gor"},
            {"merge", "gor other.gor | merge in.gor"},
            // Rows level in position, which old gorpipe orders by the rest of their text.
            {"merge", "gor in.gor | merge in.gor"},
            // Rows level in position ordered by -c: as text, as numbers with empty cells among
            // them, reversed, and with columns dropped after the merge.
            {"merge", "gor in.gor | merge -c Word in.gor"},
            {"merge", "gor in.gor | merge -c Num in.gor"},
            {"merge", "gor in.gor | merge -c Num:n in.gor"},
            {"merge", "gor in.gor | merge -c Num:rn,Word:r in.gor"},
            {"merge", "gor in.gor | merge -c Frac:n,Word in.gor"},
            {"merge", "gor in.gor | merge -c Word in.gor | select Chrom,Pos,Word"},
            // Word is at another place on the right: left to old gorpipe, which compares there.
            {"merge", "gor in.gor | merge -c Word swapped.gor"},
            {"merge", "gor in.gor | merge -s other.gor"}, {"merge", "gor in.gor | merge -i other.gor"},
            {"merge", "gor in.gor | merge -u part.gor"}, {"merge", "gor in.gor | merge -i part.gor"},
            {"merge", "gor in.gor | merge -i swapped.gor"}, {"merge", "gor in.gor | merge -e NA part.gor"},
            {"merge", "gor in.gor | merge -s -e 0 part.gor"}, {"merge", "gor part.gor | merge -s in.gor"},
            {"merge", "gor in.gor | merge -s in.gor | select Chrom,Pos,Source"},
            {"merge", "gor in.gor | merge -i -c Word:r part.gor"},
            {"merge", "gor in.gor | merge -s -e x -c Num:n in.gor"},
            {"merge", "gor in.gor | merge -s source.gor"},
            {"merge", "gor in.gor | merge -e NA part.gor | where Extra = 'NA' | select Chrom,Pos,Word"},
            {"join", "gor in.gor | join -snpsnp other.gor"},
            {"leftjoin", "gor in.gor | leftjoin -snpsnp other.gor"},
            // Columns dropped before a step that says what it reads.
            {"leftjoin", "gor in.gor | leftjoin -snpsnp other.gor | select Chrom,Pos,Word,Tag"},
            // JOIN's other forms and options run on old gorpipe; -l and -e are the native left join.
            {"join", "gor in.gor | join -snpsnp -l other.gor"},
            {"join", "gor in.gor | join -snpsnp -l -e NA other.gor"},
            {"leftjoin", "gor in.gor | leftjoin -snpsnp -e NA other.gor"},
            {"join", "gor in.gor | join -snpsnp -ic other.gor"},
            {"join", "gor in.gor | join -snpsnp -n other.gor"},
            {"join", "gor in.gor | join -snpsnp -f 15 other.gor"},
            {"join", "gor in.gor | join -snpsnp -f 15 other.gor | select Chrom,Pos,Num,Tag"},
            {"join", "gor in.gor | join -snpsnp -i other.gor"},
            {"atmax", "gor in.gor | atmax 100 Num | select Chrom,Pos,Word"},
            // Segment joins, with the options production uses most.
            {"join", "gor vars.gor | join -snpseg segs.gor"},
            {"join", "gor vars.gor | join -i -snpseg segs.gor"},
            {"join", "gor vars.gor | join -ic -maxseg 100 -snpseg -xl Gene -xr Gene segs.gor"},
            {"join", "gor vars.gor | join -e NA -l -r -snpseg -f 5 -xl Gene -xr Gene segs.gor"},
            {"join", "gor vars.gor | join -n -snpseg -xcis -xl Gene -xr Gene segs.gor"},
            {"join", "gor vars.gor | join -f 10 -varseg -xl Gene -xr Gene segs.gor"},
            {"join", "gor vars.gor | join -ic -varseg segs.gor"},
            {"join", "gor vars.gor | join -e NA -l -maxseg 50 -varseg segs.gor"},
            {"join", "gor segs.gor | join -segseg -rprefix R segs.gor"},
            {"join", "gor segs.gor | join -e NA -l -maxseg 100 -segseg segs.gor | select Chrom,Pos,Stop,distance"},
            {"join", "gor segs.gor | join -segsnp vars.gor"},
            {"join", "gor vars.gor | join -f 20 -snpsnp vars.gor"},
            {"join", "gor vars.gor | join -i -snpsnp -xl Gene -xr Gene vars.gor"},
            {"join", "gor vars.gor | join -snpseg <(gor segs.gor | where Stop - Pos > 10)"}};

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    /**
     * Native commands known to answer differently from old gorpipe, found by this comparison:
     * differences to fix, which come off this list once fixed, and documented exceptions.
     *
     * MERGE without -c puts rows at the same position left first, where old gorpipe orders them
     * by the rest of their text (a documented exception, docs/gornew-architecture.md). Old
     * gorpipe's order is had with -c naming the columns, as the -c queries above check.
     */
    private static final Set<String> NATIVE_DIFFERS = Set.of("gor other.gor | merge in.gor",
            "gor in.gor | merge in.gor", "gor in.gor | merge -i swapped.gor",
            "gor part.gor | merge -s in.gor", "gor in.gor | merge -s in.gor | select Chrom,Pos,Source");

    @Test
    public void theOldOriginalThroughTheAdaptersAnswersAsOldGorpipe() throws IOException {
        Path root = fixture();
        List<String> differences = new ArrayList<>();
        for (String[] q : QUERIES) {
            List<String> old = old(root, q[1]);
            for (String model : MODELS) {
                List<String> viaOld;
                try {
                    viaOld = gornew(root, q[1], model, Set.of(q[0]));
                } catch (RuntimeException e) {
                    differences.add(q[1] + " [" + model + "]: " + e);
                    continue;
                }
                if (!viaOld.equals(old)) {
                    differences.add(q[1] + " [" + model + "]: " + firstDifference(old, viaOld));
                }
            }
        }
        assertEquals(String.join("\n", differences), 0, differences.size());
    }

    @Test
    public void nativeCommandsAnswerAsOldGorpipeButForTheKnownDifferences() throws IOException {
        Path root = fixture();
        List<String> unexpected = new ArrayList<>();
        java.util.Set<String> differing = new java.util.TreeSet<>();
        for (String[] q : QUERIES) {
            List<String> old = old(root, q[1]);
            for (String model : MODELS) {
                List<String> nativeOut;
                try {
                    nativeOut = gornew(root, q[1], model, Set.of());
                } catch (RuntimeException e) {
                    nativeOut = List.of("failed: " + e);
                }
                if (nativeOut.equals(old)) continue;
                differing.add(q[1]);
                if (!NATIVE_DIFFERS.contains(q[1])) {
                    unexpected.add(q[1] + " [" + model + "]: " + firstDifference(old, nativeOut));
                }
            }
        }
        assertEquals("new differences:\n" + String.join("\n", unexpected), 0, unexpected.size());
        assertEquals("fixed, so off the list", new java.util.TreeSet<>(NATIVE_DIFFERS), differing);
    }

    /**
     * MERGE -c naming every column after Pos, in order, puts rows level in position in the order
     * old gorpipe's MERGE without -c does — the way to have it, documented as such.
     */
    @Test
    public void mergeDashCOnEveryColumnOrdersTiesAsOldGorpipeDoesWithout() throws IOException {
        Path root = fixture();
        List<String> old = old(root, "gor in.gor | merge in.gor");
        for (String model : MODELS) {
            assertEquals(model, old, gornew(root, "gor in.gor | merge -c Num,Frac,Word in.gor", model, Set.of()));
        }
    }

    /**
     * MERGE, ATMAX and ATMIN, JOIN, which looks a row ahead, CSVSEL, and the old RANK and GRANNO, which hold rows across batches, answer the same wherever their
     * inputs' batches end: in.gor holds three rows a position, so at these sizes runs of rows
     * level in position, and bins, straddle batches. Those differing from old gorpipe are
     * compared with gornew's own whole-batch run.
     */
    @Test
    public void rowHoldingCommandsAnswerTheSameWhereverBatchesEnd() throws IOException {
        Path root = fixture();
        for (String[] q : QUERIES) {
            if (!Set.of("merge", "atmax", "atmin", "rank", "granno", "first", "colsplit", "map",
                    "multimap", "inset", "split", "join", "csvsel").contains(q[0])) continue;
            List<String> expected = NATIVE_DIFFERS.contains(q[1])
                    ? gornew(root, q[1], "heap", Set.of()) : old(root, q[1]);
            for (String model : MODELS) {
                for (int rows : new int[]{2, 3, 7}) {
                    assertEquals(q[1] + " [" + model + ", " + rows + " rows a batch]", expected,
                            gornew(root, q[1], model, Set.of(), rows));
                }
            }
        }
    }

    /** WRITE runs on old gorpipe, and writes the file, and the .meta, old gorpipe writes. */
    @Test
    public void writeWritesWhatOldGorpipeWrites() throws IOException {
        Path root = fixture();
        for (String opts : List.of("", "-c ")) {
            old(root, "gor in.gor | write " + opts + "old.gor");
            for (String model : MODELS) {
                gornew(root, "gor in.gor | write " + opts + model + ".gor", model, Set.of());
                assertEquals(opts + model, Files.readAllLines(root.resolve("old.gor")),
                        Files.readAllLines(root.resolve(model + ".gor")));
                assertEquals(opts + model, metaWithoutQuery(root.resolve("old.gor.meta")),
                        metaWithoutQuery(root.resolve(model + ".gor.meta")));
            }
        }
        gornew(root, "gor in.gor | write -link l.gor.link linked.gorz", "heap", Set.of());
        assertTrue(Files.readString(root.resolve("l.gor.link")).contains("linked.gorz"));
    }

    @Test
    public void allRunsEveryNativeCommandOnOldGorpipe() throws IOException {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "asold")) {
            ctx.setAsOld(Set.of("all"));
            var old = org.gorpipe.gornew.planner.OldEngine.sessionFor(ctx);
            var logical = org.gorpipe.gornew.planner.OldEngine.parser(ctx, old)
                    .parse("gor in.gor | where Num > 2 | calc X Num*2 | top 3");
            String explained = logical.explainTree();
            assertTrue(explained, explained.contains("OldCommand") && !explained.contains("Selection")
                    && !explained.contains("Calc(") && !explained.contains("Limit"));
            old.close();
        }
    }

    private static List<String> gornew(Path root, String q, String model, Set<String> asOld) {
        return gornew(root, q, model, asOld, 0);
    }

    /** As gornew runs it, {@code batchRows} rows a batch, or the default when 0. */
    private static List<String> gornew(Path root, String q, String model, Set<String> asOld, int batchRows) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "asold")) {
            ctx.setRowModel(RowModels.require(model));
            if (batchRows > 0) ctx.setBatchSize(batchRows);
            ctx.setAsOld(asOld);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return lines(bytes.toString(StandardCharsets.UTF_8));
    }

    /** Old gorpipe's answer, without the ChromNOR and PosNOR its NOR rows lead with, as its CLI writes it. */
    private static List<String> old(Path root, String q) {
        List<String> out = lines(gorsat.TestUtils.runGorPipe(q, root.toString(),
                oldCache(root), false, "", new String[]{"test", "user_data", "result_cache"}));
        if (out.isEmpty() || !out.get(0).startsWith("ChromNOR\tPosNOR\t")) return out;
        List<String> nor = new ArrayList<>(out.size());
        for (String line : out) nor.add(line.split("\t", 3)[2]);
        return nor;
    }

    /** A .meta file's lines but the query, which names the file written. */
    private static List<String> metaWithoutQuery(Path meta) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(meta)) if (!line.startsWith("## QUERY")) out.add(line);
        return out;
    }

    private static List<String> lines(String text) {
        List<String> out = new ArrayList<>(List.of(text.split("\n")));
        if (!out.isEmpty()) out.set(0, out.get(0).replaceFirst("^#", ""));
        return out;
    }

    private static String firstDifference(List<String> expected, List<String> actual) {
        int n = Math.min(expected.size(), actual.size());
        for (int i = 0; i < n; i++) {
            if (!expected.get(i).equals(actual.get(i))) {
                return "line " + i + ": expected <" + expected.get(i) + "> got <" + actual.get(i) + ">";
            }
        }
        return "expected " + expected.size() + " lines, got " + actual.size();
    }

    private Path fixture() throws IOException {
        Path root = tmp.newFolder().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\n");
        String[] words = {"apple", "", "banana", "x", "cherry"};
        for (int i = 0; i < 60; i++) {
            sb.append(i < 40 ? "chr1" : "chr2").append('\t').append(100 + (i % 40 / 3) * 10).append('\t')
              .append(i % 3 == 0 ? "" : String.valueOf((i * 7) % 11 - 2)).append('\t')
              .append(i % 4 == 0 ? "" : String.format(Locale.ROOT, "%.2f", (i % 9) / 3.0)).append('\t')
              .append(i % 5 == 0 ? "" : words[i % words.length]).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        StringBuilder swapped = new StringBuilder("#Chrom\tPos\tWord\tNum\tFrac\n");
        for (String line : sb.toString().split("\n")) {
            if (line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            swapped.append(c[0]).append('\t').append(c[1]).append('\t').append(c[4]).append('\t')
                   .append(c[2]).append('\t').append(c[3]).append('\n');
        }
        Files.writeString(root.resolve("swapped.gor"), swapped.toString());
        // Word at the same place as in in.gor, Num typed otherwise, and a column of its own.
        StringBuilder part = new StringBuilder("#Chrom\tPos\tnum\tFRAC\tWord\tExtra\n");
        StringBuilder source = new StringBuilder("#Chrom\tPos\tSource\tsource\n");
        for (int i = 0; i < 30; i++) {
            String chrom = i < 20 ? "chr1" : "chr2";
            int pos = 95 + i * 7;
            part.append(chrom).append('\t').append(pos).append("\tn").append(i % 4).append('\t')
                .append(i % 3).append('\t').append(i % 2 == 0 ? "apple" : "kiwi").append('\t')
                .append(i * 3).append('\n');
            source.append(chrom).append('\t').append(pos).append("\ts").append(i).append("\tt\n");
        }
        Files.writeString(root.resolve("part.gor"), part.toString());
        Files.writeString(root.resolve("source.gor"), source.toString());
        StringBuilder other = new StringBuilder("#Chrom\tPos\tTag\n");
        for (int i = 0; i < 20; i++) {
            other.append(i < 12 ? "chr1" : "chr2").append('\t').append(100 + i * 10).append('\t')
                 .append("t").append(i).append('\n');
        }
        Files.writeString(root.resolve("other.gor"), other.toString());
        // A lookup by Word, one key twice, and a list to split.
        Files.writeString(root.resolve("words.tsv"), "#Word\tScore\tKind\n"
                + "apple\t1\tfruit\n" + "banana\t2\tfruit\n" + "x\t3\tletter\n" + "apple\t4\tagain\n"
                + "cherry\t\t\n");
        // MAP lookups: a short line, an empty key, a key in two cases and on two lines, empty
        // values; two key columns; no header; a number column; and number keys.
        Files.writeString(root.resolve("lookup.tsv"), "#Word\tNum2\tTag\n"
                + "apple\t1\ta\n" + "apple\t2\n" + "\t9\tempty\n" + "Banana\t5\tB\n"
                + "banana\t6\t\n" + "x\t\tx1\n" + "x\t7\tx2\n");
        Files.writeString(root.resolve("pair.tsv"), "#Chrom\tWord\tV\n"
                + "chr1\tapple\t1\n" + "chr2\tapple\t2\n" + "chr2\tx\t3\n");
        // A byte that is not UTF-8, read as U+FFFD, and one that is.
        Files.write(root.resolve("enc.tsv"), ("#Word\tA\n" + "x\tcaf\u00e9\n").getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("enc.tsv"), new byte[]{'a', 'p', 'p', 'l', 'e', '\t', 'c', (byte) 0xE9, '\n'},
                java.nio.file.StandardOpenOption.APPEND);
        // Bytes that are not UTF-8, in a .gor with CRLF line ends and in a NOR file without a
        // header: old gorpipe reads each as U+FFFD.
        Files.write(root.resolve("bad.gor"), new byte[]{'#', 'C', 'h', 'r', 'o', 'm', '\t', 'P', 'o', 's', '\t',
                'W', '\r', '\n', 'c', 'h', 'r', '1', '\t', '1', '\t', 'a', (byte) 0xFF, (byte) 0xFE, 'b', '\r', '\n',
                'c', 'h', 'r', '1', '\t', '2', '\t', 'a', (byte) 0xC3, '\r', '\n'});
        Files.write(root.resolve("bad.tsv"), new byte[]{'W', '\t', 'N', '\n', 'x', (byte) 0xE2, (byte) 0x82, '\t',
                '1', '\n'});
        Files.writeString(root.resolve("nn.gor"), "#Chrom\tPos\tV\tG\n" + "chr1\t1\t5\ta\n"
                + "chr1\t2\t3,4\ta\n" + "chr1\t3\tx\tb\n" + "chr1\t4\t2\ta\n" + "chr1\t5\tNA\tb\n"
                + "chr1\t6\t 7\ta\n" + "chr1\t7\tinfo\tc\n" + "chr1\t8\t-Inf\tc\n" + "chr1\t9\tnan\tb\n"
                + "chr1\t10\t 6 \tb\n" + "chr1\t11\t1e2\ta\n" + "chr1\t12\t\tb\n" + "chr2\t1\tNA\td\n");
        Files.writeString(root.resolve("nh.txt"), "apple\t1\nbanana\t2\n");
        Files.writeString(root.resolve("num.tsv"), "#Word\tLen\napple\t5\nbanana\t12\nx\t3\n");
        Files.writeString(root.resolve("numkey.tsv"), "#Num\tN\n1\tone\n-2\tmtwo\n4\tfour\n");
        // in.gor split in two by chromosome, a dictionary of the halves, a tag file, and a NOR
        // file whose first line is no header.
        StringBuilder half1 = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\n");
        StringBuilder half2 = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\n");
        for (String line : sb.toString().split("\n")) {
            if (line.startsWith("chr1\t")) half1.append(line).append('\n');
            else if (line.startsWith("chr2\t")) half2.append(line).append('\n');
        }
        Files.writeString(root.resolve("h1.gor"), half1.toString());
        Files.writeString(root.resolve("h2.gor"), half2.toString());
        Files.writeString(root.resolve("halves.gord"), "h1.gor\tA\nh2.gor\tB\n");
        Files.writeString(root.resolve("tags.txt"), "B\n");
        Files.writeString(root.resolve("nohead.tsv"), "Word\tV\napple\t1\nx\t2\n");
        Files.writeString(root.resolve("list.gor"), "#Chrom\tPos\tList\tOther\n"
                + "chr1\t10\ta,b,c\to1\n" + "chr1\t20\t\to2\n" + "chr1\t20\tz\to3\n" + "chr2\t5\tp,q\to4\n");
        Files.writeString(root.resolve("set.tsv"), "#Word\napple\nx\n");
        Files.writeString(root.resolve("setnh.txt"), "apple\nbanana\n");
        Files.writeString(root.resolve("lists.gor"), "#Chrom\tPos\tA\tB\tC\tD\n"
                + "chr1\t10\ta, b,c\tx;y\tk\t1,10\n" + "chr1\t20\t\t\tm,n\t7\n" + "chr1\t30\tsolo\tp;q;r\to\t2, 30,4\n"
                + "chr2\t5\td;e\tu,v\t\t9\n" + "chr2\t7\t sp \tw\tz\t6,1\n");
        Files.writeString(root.resolve("at.gor"), "#Chrom\tPos\tVal\tTxt\n"
                // a tie for the largest, and a tie for the smallest
                + "chr1\t10\t5\talpha\n" + "chr1\t20\t9\tzeta\n" + "chr1\t30\t9\tbeta\n"
                + "chr1\t40\t1\tzeta\n" + "chr1\t50\t1\t\n"
                // the first row of the bin is empty
                + "chr1\t1010\t\tgamma\n" + "chr1\t1020\t3\tdelta\n"
                // an empty row later in the bin
                + "chr1\t2010\t3\tx\n" + "chr1\t2020\t\t\n" + "chr1\t2030\t7\ty\n"
                // a bin boundary: 1000 belongs to the first bin, 3000 to the third
                + "chr1\t3000\t2\tq\n" + "chr1\t3001\t4\tr\n");
        // Variants and segments for the segment joins: segments of many lengths, some long
        // enough to start before -maxseg reaches back, on chromosomes the other side lacks.
        java.util.Random rnd = new java.util.Random(7);
        String[] genes = {"g1", "g2", "G1"};
        StringBuilder vars = new StringBuilder("#Chrom\tPos\tRef\tAlt\tGene\n");
        for (String c : new String[] {"chr1", "chr2", "chr3"}) {
            int p = 50;
            for (int k = 0; k < 60; k++) {
                p += rnd.nextInt(60);
                vars.append(c).append('\t').append(p).append('\t')
                    .append(new String[] {"A", "GT", "TTA"}[rnd.nextInt(3)]).append("\tC\t")
                    .append(genes[rnd.nextInt(3)]).append('\n');
            }
        }
        Files.writeString(root.resolve("vars.gor"), vars.toString());
        List<int[]> segs = new ArrayList<>();
        for (int c = 0; c < 4; c++) {
            for (int k = 0; k < 40; k++) {
                int p = rnd.nextInt(3600);
                segs.add(new int[] {c, p, p + new int[] {1, 5, 40, 300, 2000}[rnd.nextInt(5)], rnd.nextInt(3)});
            }
        }
        segs.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        String[] segChroms = {"chr1", "chr2", "chr4", "chr5"};
        StringBuilder seg = new StringBuilder("#Chrom\tPos\tStop\tGene\n");
        for (int[] g : segs) {
            seg.append(segChroms[g[0]]).append('\t').append(g[1]).append('\t').append(g[2]).append('\t')
               .append(genes[g[3]]).append('\n');
        }
        Files.writeString(root.resolve("segs.gor"), seg.toString());
        // CSVSEL's horizontal values: two buckets of four tags, eight characters a row.
        String zipped = org.gorpipe.gor.util.ColumnCompressUtil.deflate("33332222", 0);
        Files.writeString(root.resolve("hor.gor"), "#Chrom\tPos\tRef\tAlt\tbucket\tvalues\n"
                + "chr1\t100\tA\tC\tb0\t01230123\n" + "chr1\t100\tA\tC\tb1\t32103210\n"
                + "chr1\t100\tA\tG\tb1\t11112222\n" + "chr1\t100\tA\tG\tbX\t99999999\n"
                + "chr1\t101\tA\tC\tb1\t00001111\n" + "chr1\t150\tA\tC\tbX\t99999999\n"
                + "chr1\t200\tG\tT\tb0\t11112222\n" + "chr1\t200\tG\tT\tb0\t22223333\n"
                + "chr1\t200\tG\tT\tb1\t" + zipped + "\n" + "chr2\t5\tC\tA\tb1\t00000000\n");
        Files.writeString(root.resolve("hors.gor"), "#Chrom\tPos\tRef\tAlt\tbucket\tvalues\n"
                + "chr1\t100\tA\tC\tb0\t0,1,22,3\n" + "chr1\t100\tA\tC\tb1\t3,2,1,0\n"
                + "chr1\t200\tG\tT\tb0\t1,,1,1\n" + "chr1\t200\tC\tT\tb1\t4,5,6,7\n");
        StringBuilder buckets = new StringBuilder("#PN\tbucket\n");
        for (int t = 0; t < 8; t++) buckets.append('T').append(t).append("\tb").append(t / 4).append('\n');
        Files.writeString(root.resolve("buckets.tsv"), buckets.toString());
        Files.writeString(root.resolve("bucknh.tsv"), buckets.substring(buckets.indexOf("\n") + 1));
        Files.writeString(root.resolve("select.tsv"), "#PN\nT5\nT1\nT6\n");
        Files.writeString(root.resolve("selnh.tsv"), "T5\nT1\n");
        Files.writeString(root.resolve("selrep.tsv"), "#PN\nT5\nT1\n#deleted#T6\nT5\nT0\n");
        return root;
    }

    /** A cache folder for old gorpipe in the test's own folder, so it leaves nothing in the temp directory. */
    private static String oldCache(java.nio.file.Path root) {
        java.nio.file.Path dir = root.resolve(".old-cache");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return dir.toString();
    }
}
