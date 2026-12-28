package io.github.codexdroid;

import java.util.ArrayList;
import java.util.List;

/** Exercise parsing on the JVM without Android, network access or a phone. */
public final class MarkdownTest implements Markdown.Output {
  final List<String> blocks = new ArrayList<>();
  String[] alignment;
  List<String[]> rows;

  public void prose(String text) {
    blocks.add(text);
  }

  public void code(String language, String source) {
    blocks.add(language + "\n" + source);
  }

  public void table(String source, String[] dividers, List<String[]> contents) {
    blocks.add(source);
    alignment = dividers;
    rows = contents;
  }

  private static MarkdownTest render(String text) {
    MarkdownTest output = new MarkdownTest();
    Markdown.render(text, output);
    return output;
  }

  public static void main(String[] args) {
    String grid =
        "| Name | Result | Count |\n| :-- | :-: | --: |\n"
            + "| x \\| y | `a | b` | 0 |\n| a<br />b | `<br>` | |";
    MarkdownTest report = render("Intro\n\n" + grid + "\n\n```sql\n  a | b\n```\nDone");
    assert report.blocks.size() == 4;
    assert report.blocks.get(1).equals(grid);
    assert report.blocks.get(2).equals("sql\n  a | b");
    assert report.blocks.get(3).equals("Done");
    assert report.alignment[1].equals(":-:");
    assert report.rows.get(1)[0].equals("x | y");
    assert report.rows.get(1)[1].equals("`a | b`");
    assert report.rows.get(2)[0].equals("a\nb");
    assert report.rows.get(2)[1].equals("`<br>`");
    assert report.rows.get(2)[2].isEmpty();

    MarkdownTest compact = render("A | B\r\n-- | --:\r\n1 | 2\r\nTrailing prose");
    assert compact.rows.size() == 2;
    assert compact.blocks.get(1).equals("Trailing prose");
    assert render("a | b\n-- | -- | --").rows == null;
    assert render("x | y\n-- | a").rows == null;
    assert render("````md\n```\n" + grid + "\n```\n````").rows == null;
    assert render("~~~\n" + grid).blocks.get(0).equals("\n" + grid);
    assert !Markdown.hasStructure("log | 123\nother | 345");
    assert Markdown.hasStructure(grid);
    assert Markdown.hasStructure("A | B\n:--- | ---:");
    assert Markdown.hasStructure("Start\n  ```sql\nSELECT 1");

    StringBuilder large = new StringBuilder("Run | Duration\n---: | ---:\n");
    for (int i = 1; i <= 150; i++) large.append(i).append(" | 52.3 milliseconds on cold start\n");
    assert large.length() > 4800;
    assert render(large.toString()).rows.get(150)[0].equals("150");
  }
}
