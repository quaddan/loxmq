/*
 * loxmq — text made safe for HTML
 *
 * Vanilla JS, no deps. One definition for every page: text that comes from
 * the Miniserver, from MQTT or from a log file is escaped before it becomes
 * part of the page. Loaded in <head>, before the script of the page.
 */
(function (window) {
    'use strict';

    /**
     * `value` as text for an HTML element or a quoted attribute: the five
     * characters & < > " ' become entities. null and undefined give an
     * empty string; anything else is converted to text first.
     */
    function escapeHtml(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    /**
     * `text` escaped, with the first match of `pattern` (a RegExp) wrapped
     * in <span class="…">. The match is looked for in the text as it is and
     * each piece is escaped on its own: a search for "lt" or "amp" must not
     * cut the entity of a < or a & in two.
     */
    function highlightHtml(text, pattern, className) {
        var source = String(text == null ? '' : text);
        var match  = pattern ? pattern.exec(source) : null;
        if (pattern) pattern.lastIndex = 0;
        if (!match || match[0] === '') return escapeHtml(source);
        return escapeHtml(source.slice(0, match.index)) +
               '<span class="' + escapeHtml(className) + '">' + escapeHtml(match[0]) + '</span>' +
               escapeHtml(source.slice(match.index + match[0].length));
    }

    window.escapeHtml    = escapeHtml;
    window.highlightHtml = highlightHtml;
})(window);
