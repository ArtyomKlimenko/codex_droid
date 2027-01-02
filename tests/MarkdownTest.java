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

  private static void links() {
    String report = "https://example.test/a_(b(c))?view=full&n=2#итог";
    String source = "[Отчёт](" + report + "), (http://127.0.0.1:8123/plain), «www.example.org».";
    List<WebLink> found = WebLink.find(source, true);
    assert found.size() == 3;
    WebLink first = found.get(0);
    assert first.url.equals(report);
    assert source.substring(first.labelStart, first.labelEnd).equals("Отчёт");
    assert source.substring(first.start, first.end).equals("[Отчёт](" + report + ")");
    assert found.get(1).url.equals("http://127.0.0.1:8123/plain");
    assert found.get(2).url.equals("https://www.example.org");
    WebLink own = WebLink.find(source, false).get(0);
    assert source.substring(own.start, own.end).equals(report);
    List<WebLink> labeled = WebLink.find("[https://one.test](https://two.test/page)", true);
    assert labeled.size() == 1 && labeled.get(0).url.equals("https://two.test/page");
    assert WebLink.find("file:///data/a intent://a content://b javascript:open()", true).isEmpty();
    assert WebLink.find("https:// http:///path https://a@b.test foohttps://x", true).isEmpty();
    assert WebLink.find("HTTP://[::1]:8000/path.", true).get(0).url.equals("HTTP://[::1]:8000/path");
    assert WebLink.find("a\n".repeat(5000) + "[Last](https://example.test/end)", true)
        .get(0).url.endsWith("/end");
    assert WebLink.find("[bad](https://bad.test/%zz) https://good.test/", true).size() == 1;
    assert WebLink.find("https://one.test/a\n[Two](https://two.test/b)", true).size() == 2;
  }

  public static void main(String[] args) {
    links();
    java.util.Set<String> names = java.util.Set.of("Ответ.txt", "Ответ.txt копия.pdf");
    assert Markdown.fileAt("Файл · Ответ.txt копия.pdf.", 7, names).equals("Ответ.txt копия.pdf");
    assert Markdown.fileAt("File · Ответ.txt", 7, names).equals("Ответ.txt");
    assert Markdown.fileAt("File · Ответ.txt.old", 7, names).isEmpty();
    assert Markdown.fileAt("File · missing.txt", 7, names).isEmpty();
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
