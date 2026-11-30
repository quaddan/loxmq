/* loxmq — light/dark theme switch.
 *
 * Loaded synchronously in <head> (after i18n.js) so the theme is applied before
 * the first paint — no flash of the wrong theme. Precedence:
 *   1. the user's explicit choice (localStorage), else
 *   2. the operator default injected server-side on <html data-default-theme>
 *      (loxone.management.default-theme = light|dark; `auto`/absent falls
 *      through), else
 *   3. the OS `prefers-color-scheme`.
 * The toggle button (#theme-toggle) sits just left of the language selector. */
(function ()
{
    'use strict';
    var KEY = 'theme';

    // Operator default injected server-side on <html data-default-theme>.
    // 'light'/'dark' force the default; 'auto' or absent → fall through to the OS.
    function operatorDefault()
    {
        var v = document.documentElement.getAttribute( 'data-default-theme' );
        return ( v === 'light' || v === 'dark' ) ? v : null;
    }

    function current()
    {
        var saved = localStorage.getItem( KEY );
        if ( saved === 'light' || saved === 'dark' ) { return saved; }
        var op = operatorDefault();
        if ( op ) { return op; }
        return ( window.matchMedia && window.matchMedia( '(prefers-color-scheme: light)' ).matches )
               ? 'light' : 'dark';
    }

    function apply( theme )
    {
        document.documentElement.setAttribute( 'data-theme', theme );
        var btn = document.getElementById( 'theme-toggle' );
        if ( btn )
        {
            // Show the icon of the theme you would switch TO.
            btn.textContent = ( theme === 'light' ) ? '🌙' : '☀️';   // 🌙 / ☀️
        }
    }

    // Runs in <head>, before the body paints → no flash.
    apply( current() );

    function wire()
    {
        var btn = document.getElementById( 'theme-toggle' );
        if ( !btn ) { return; }
        apply( document.documentElement.getAttribute( 'data-theme' ) || current() );
        btn.addEventListener( 'click', function ()
        {
            var next = ( document.documentElement.getAttribute( 'data-theme' ) === 'light' ) ? 'dark' : 'light';
            localStorage.setItem( KEY, next );
            apply( next );
        } );
    }

    if ( document.readyState === 'loading' )
    {
        document.addEventListener( 'DOMContentLoaded', wire );
    }
    else
    {
        wire();
    }
})();
