package com.deatrg.dailyarticle.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 各数据源解析器的 fixture 回归：站点改版时先在这里炸，而不是靠真机发现静默切备源。
 * 样本结构按各源已实测的真实选择器构造。
 */
class SourceParserTest {

    // ---------- 中国作家网 ----------

    @Test
    fun chinawriterParsesTitleAuthorAndBlocksInOrder() {
        val html = """
            <html><head><title>冬至--中国作家网</title></head><body>
            <h6 class="end_tit"><em>冬至</em></h6>
            <div class="end_info">来源：文艺报 | 胡学文 2026年09月11日08:58</div>
            <div class="end_article">
              <p>第一段<br>第二行</p><h3>小节一</h3>
              <p><img src="http://img.example.com/a.jpg" alt="插图说明"></p>
              <p>第二段</p>
            </div></body></html>
        """.trimIndent()
        val a = ChinawriterSource().parseDetail(html, "https://www.chinawriter.com.cn/n1/x.html")
        assertEquals("冬至", a.title)
        assertEquals("胡学文", a.author)
        assertEquals("chinawriter.com.cn", a.source)
        assertEquals(
            listOf(
                Block.Para("第一段"),
                Block.Para("第二行"),
                Block.Subhead("小节一"),
                Block.Image("https://img.example.com/a.jpg", "插图说明"),
                Block.Para("第二段"),
            ),
            a.blocks,
        )
    }

    @Test
    fun chinawriterRejectsCataloguePageAndParsesAuthorEdges() {
        val dirHtml = """
            <h6 class="end_tit"><em>十月杂志目录</em></h6>
            <div class="end_info">来源：文艺报</div>
            <div class="end_article"><p>目录内容</p></div>
        """.trimIndent()
        assertThrows(ArticleException.EmptyContent::class.java) {
            ChinawriterSource().parseDetail(dirHtml, "https://www.chinawriter.com.cn/n1/x.html")
        }
        val s = ChinawriterSource()
        assertEquals("", s.parseAuthor("只有日期 2026年01月01日"))
        assertEquals("", s.parseAuthor("来源：文艺报 2026年01月01日"))
        assertEquals("胡学文", s.parseAuthor("来源：文艺报 | 胡学文 2026年01月01日"))
    }

    // ---------- 读书网 ----------

    @Test
    fun dushuParsesAndResolvesRelativeImage() {
        val html = """
            <div class="article-detail"><h1>每日一读标题</h1></div>
            <div class="article-info">作者：张三</div>
            <div class="text"><p>正文一</p><img src="/img/x.jpg"><h2>小节</h2><p>正文二</p></div>
        """.trimIndent()
        val a = DushuSource().parse(html, "https://www.dushu.com/meiwen/")
        assertEquals("每日一读标题", a.title)
        assertEquals("作者：张三", a.author)
        assertEquals(
            listOf(
                Block.Para("正文一"),
                Block.Image("https://www.dushu.com/img/x.jpg", ""),
                Block.Subhead("小节"),
                Block.Para("正文二"),
            ),
            a.blocks,
        )
    }

    @Test
    fun dushuMissingBodyThrowsParseError() {
        assertThrows(ArticleException.ParseError::class.java) {
            DushuSource().parse("<div class='article-detail'><h1>t</h1></div>", "https://www.dushu.com/")
        }
    }

    // ---------- 散文网 ----------

    @Test
    fun sanwenwangFiltersPromoAndAds() {
        val html = """
            <div class="title"><h1>散文标题</h1></div>
            <div class="info">2026-01-01 作者：<a>李四</a></div>
            <div class="content">
              <p>首发散文网：https://www.sanwenwang.com/abc.html</p>
              <p>真正文段落。</p>
              <script>var ad = 1;</script>
              <div class="adcontent">广告文案</div>
              <p>第二段。</p>
            </div>
        """.trimIndent()
        val a = SanwenwangSource().parseDetail(html, "https://www.sanwenwang.com/sanwen/1.html")
        assertEquals("散文标题", a.title)
        assertEquals("李四", a.author)
        assertEquals(listOf(Block.Para("真正文段落。"), Block.Para("第二段。")), a.blocks)
    }

    // ---------- 短文学 ----------

    @Test
    fun duwenzhangParsesAuthorLinkAndBody() {
        val html = """
            <h1>短文标题</h1>
            <table><tr><td class="author">作者：<a>王五</a> 来源：网络</td></tr></table>
            <div id="wenzhangziti">
              <script>tracker()</script>
              <P>第一段</P>
              <p><img src="http://img.example.com/b.jpg" alt="配图"></p>
              <P>第二段</P>
            </div>
        """.trimIndent()
        val a = DuwenzhangSource().parseDetail(html, "https://www.duwenzhang.com/wenzhang/1.html")
        assertEquals("短文标题", a.title)
        assertEquals("王五", a.author)
        assertEquals(
            listOf(
                Block.Para("第一段"),
                Block.Image("https://img.example.com/b.jpg", "配图"),
                Block.Para("第二段"),
            ),
            a.blocks,
        )
    }

    // ---------- 古诗文 ----------

    @Test
    fun gushiwenSplitsPoemByBrAndJoinsAuthorDynasty() {
        val html = """
            <h1>静夜思</h1>
            <p class="source"><a>李白</a><a>〔唐〕</a></p>
            <div class="contson">床前明月光，<br>疑是地上霜。<br>举头望明月，<br>低头思故乡。</div>
        """.trimIndent()
        val a = GushiwenSource().parseDetail(html, "https://www.gushiwen.cn/shiwenv_1.aspx")
        assertEquals("静夜思", a.title)
        assertEquals("李白〔唐〕", a.author)
        assertEquals(4, a.blocks.filterIsInstance<Block.Para>().size)
        assertEquals(Block.Para("床前明月光，"), a.blocks.first())
    }

    // ---------- ONE·一个 ----------

    @Test
    fun oneParsesHtmlAndUpgradesImageHttps() {
        val content = """<p>第一段</p><p><img src="http://img.example.com/c.jpg" alt="题图"></p><p>第二段</p>"""
        val a = OneSource().parseEssay(content, "ONE标题", "ONE作者")
        assertEquals(
            listOf(
                Block.Para("第一段"),
                Block.Image("https://img.example.com/c.jpg", "题图"),
                Block.Para("第二段"),
            ),
            a.blocks,
        )
    }

    @Test
    fun oneFallsBackToBrSplittingWhenNoParagraphs() {
        val a = OneSource().parseEssay("第一行<br>第二行", "t", "au")
        assertEquals(listOf(Block.Para("第一行"), Block.Para("第二行")), a.blocks)
    }

    // ---------- 知乎日报 ----------

    @Test
    fun zhihuSkipsAvatarAndPrefersDataOriginal() {
        val story = ZhihuSource.Story(id = "1", title = "知乎标题", hint = "作者甲")
        val body = """
            <div class="meta"><img src="https://pic.example.com/avatar.jpg"></div>
            <p>正文段。</p>
            <h2>小标题</h2>
            <p><img data-original="http://pic.example.com/x.jpg" src="https://pic.example.com/thumb.jpg"></p>
        """.trimIndent()
        val a = ZhihuSource().parseDetail(body, story)
        assertEquals("知乎标题", a.title)
        assertEquals("作者甲", a.author)
        assertEquals(
            listOf(
                Block.Para("正文段。"),
                Block.Subhead("小标题"),
                Block.Image("https://pic.example.com/x.jpg", ""),
            ),
            a.blocks,
        )
    }

    // ---------- 60 秒 / 一言（JSON） ----------

    @Test
    fun seventySecondsParsesNewsAndTip() {
        val json = JSONObject(
            """{"data":{"date":"2026-12-09","news":["新闻一"," 新闻二 ",""],"tip":"微语内容"}}"""
        )
        val a = SeventySecondsSource().parse(json, java.time.LocalDate.parse("2026-12-09"))
        assertTrue(a.title.contains("2026-12-09"))
        assertEquals(
            listOf(
                Block.Para("新闻一"),
                Block.Para("新闻二"),
                Block.Subhead("微语"),
                Block.Para("微语内容"),
            ),
            a.blocks,
        )
        assertThrows(ArticleException.ParseError::class.java) {
            SeventySecondsSource().parse(JSONObject("{}"), java.time.LocalDate.parse("2026-12-09"))
        }
    }

    @Test
    fun hitokotoParsesSentenceFromWho() {
        val json = JSONObject("""{"hitokoto":"句子。","from":"来源书","from_who":"作者"}""")
        val a = HitokotoSource().parse(json)
        assertEquals("来源书", a.title)
        assertEquals("作者", a.author)
        assertEquals(listOf(Block.Para("句子。"), Block.Subhead("出处：来源书")), a.blocks)
        assertThrows(ArticleException.EmptyContent::class.java) {
            HitokotoSource().parse(JSONObject("""{"hitokoto":" "}"""))
        }
    }
}
