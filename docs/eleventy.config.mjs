import { DateTime } from "luxon";
import fs from "fs";
import pluginNavigation from "@11ty/eleventy-navigation";
import pluginSyntaxHighlight from "@11ty/eleventy-plugin-syntaxhighlight";
import pluginAncestry from "@tigersway/eleventy-plugin-ancestry";
import metagen from "eleventy-plugin-metagen";
import { parseDocument } from "htmlparser2";
import markdownIt from "markdown-it";
import markdownItAnchor from "markdown-it-anchor";
import markdownItPlantUML from "markdown-it-plantuml";

const tocDefaults = {
  tags: ["h1", "h2", "h3"],
  ignoredElements: [],
  wrapper: "nav",
  wrapperClass: "toc",
  headingText: "",
  headingTag: "h2",
};

function tocMatchesIgnored(node, selectors) {
  return selectors.some((selector) => {
    if (selector.startsWith(".")) {
      return (node.attribs.class || "")
        .split(/\s+/)
        .includes(selector.slice(1));
    }
    if (selector.startsWith("#")) {
      return node.attribs.id === selector.slice(1);
    }
    return node.name === selector;
  });
}

function tocText(node, ignoredElements) {
  if (node.type === "text") {
    return node.data;
  }
  if (node.type === "tag" && tocMatchesIgnored(node, ignoredElements)) {
    return "";
  }
  return (node.children || [])
    .map((child) => tocText(child, ignoredElements))
    .join("");
}

function tocItemParent(previous, current) {
  if (current.level > previous.level) {
    return previous;
  }
  if (current.level === previous.level) {
    return previous.parent;
  }
  return tocItemParent(previous.parent, current);
}

function renderTocItem(item) {
  let markup = "";
  if (item.slug && item.text) {
    markup += `
                    <li><a href="#${item.slug}">${item.text}</a>
            `;
  }
  if (item.children.length > 0) {
    markup += `
                <ol>
                    ${item.children.map(renderTocItem).join("\n")}
                </ol>
            `;
  }
  if (item.slug && item.text) {
    markup += "\t\t</li>";
  }
  return markup;
}

function buildToc(content, options = {}) {
  const opts = { ...tocDefaults, ...options };
  const tags = new Set(opts.tags);
  const headings = [];
  const walk = (node) => {
    for (const child of node.children || []) {
      if (child.type === "tag") {
        if (
          tags.has(child.name) &&
          child.attribs.id !== undefined &&
          !("data-toc-exclude" in child.attribs)
        ) {
          headings.push(child);
        }
        walk(child);
      }
    }
  };
  walk(parseDocument(String(content ?? "")));

  const root = { level: 0, children: [] };
  root.parent = root;
  let previous = root;
  for (const heading of headings) {
    const current = {
      slug: heading.attribs.id,
      text: tocText(heading, opts.ignoredElements).trim(),
      level: +heading.name.slice(1),
      children: [],
    };
    current.parent = tocItemParent(previous, current);
    current.parent.children.push(current);
    previous = current;
  }

  if (!root.children.length) {
    return "";
  }
  let html = "";
  if (opts.headingText) {
    html += `<${opts.headingTag}>${opts.headingText}</${opts.headingTag}>\n`;
  }
  html += `<${opts.wrapper} class="${opts.wrapperClass}">${renderTocItem(root)}</${opts.wrapper}>`;
  return html;
}

export default function (eleventyConfig) {
  eleventyConfig.addPlugin(pluginNavigation);
  eleventyConfig.addPlugin(pluginSyntaxHighlight);
  eleventyConfig.addPlugin(pluginAncestry);
  eleventyConfig.addPlugin(metagen);
  eleventyConfig.addFilter("toc", (content, opts) => buildToc(content, opts));

  eleventyConfig.setDataDeepMerge(true);

  eleventyConfig.addLayoutAlias("post", "layouts/post.njk");

  eleventyConfig.addFilter("readableDate", (dateObj) => {
    return DateTime.fromJSDate(dateObj, { zone: "utc" }).toFormat(
      "dd LLL yyyy",
    );
  });

  // https://html.spec.whatwg.org/multipage/common-microsyntaxes.html#valid-date-string
  eleventyConfig.addFilter("htmlDateString", (dateObj) => {
    return DateTime.fromJSDate(dateObj, { zone: "utc" }).toFormat(
      "yyyy-LL-dd",
    );
  });

  // Resolve a site-relative path against the configured site URL.
  eleventyConfig.addFilter("absolutePageUrl", (path, base) => {
    return new URL(path, base).href;
  });

  // Remove trailing # in automatic generated toc, because of
  // anchors added at the end of the titles.
  eleventyConfig.addFilter("stripHash", (toc) => {
    return toc.replace(/ #\<\/a\>/g, "</a>");
  });

  // Get the first `n` elements of a collection.
  eleventyConfig.addFilter("head", (array, n) => {
    if (n < 0) {
      return array.slice(n);
    }

    return array.slice(0, n);
  });

  // Get the lowest in a list of numbers.
  eleventyConfig.addFilter("min", (...numbers) => {
    return Math.min.apply(null, numbers);
  });

  // Current year, resolved at build time.
  eleventyConfig.addShortcode("year", () => `${new Date().getFullYear()}`);

  eleventyConfig.addPassthroughCopy("img");
  eleventyConfig.addPassthroughCopy("css");
  eleventyConfig.addPassthroughCopy("js");

  // Redirects (for Cloudflare)
  eleventyConfig.addPassthroughCopy({ _redirects: "_redirects" });

  /* Markdown Overrides */
  let markdownLibrary = markdownIt({
    html: true,
    breaks: false,
    linkify: true,
  })
    .use(markdownItAnchor, {
      permalink: markdownItAnchor.permalink.linkInsideHeader({
        symbol: "#",
        class: "direct-link",
      }),
    })
    .use(markdownItPlantUML, {});
  eleventyConfig.setLibrary("md", markdownLibrary);

  // Browsersync Overrides
  eleventyConfig.setBrowserSyncConfig({
    callbacks: {
      ready: function (err, browserSync) {
        const content_404 = fs.readFileSync("_dist/404.html");

        browserSync.addMiddleware("*", (req, res) => {
          // Provides the 404 content without redirect.
          res.write(content_404);
          res.end();
        });
      },
    },
    ui: false,
    ghostMode: false,
  });

  return {
    templateFormats: ["md", "njk", "html", "liquid", "11ty.js"],

    // If your site lives in a different subdirectory, change this.
    // Leading or trailing slashes are all normalized away, so don't worry about those.

    // If you don't have a subdirectory, use "" or "/" (they do the same thing)
    // This is only used for link URLs (it does not affect your file structure)
    // Best paired with the `url` filter: https://www.11ty.dev/docs/filters/url/

    // You can also pass this in on the command line using `--pathprefix`
    // pathPrefix: "/",

    markdownTemplateEngine: "liquid",
    htmlTemplateEngine: "njk",
    dataTemplateEngine: "njk",

    // These are all optional, defaults are shown:
    dir: {
      input: ".",
      includes: "_includes",
      data: "_data",
      output: "_dist",
    },
  };
}
