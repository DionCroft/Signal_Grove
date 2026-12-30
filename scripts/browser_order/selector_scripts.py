"""Fixed browser operations for the four-row synthetic catalogue."""
from hermes_driver import FORM, open_catalogue


# Keep the seen document in this tab only. The separate observer checks the visible
# fields against the HTTP response before releasing a choice to this second call.
_OBSERVE = """
if not js('''(() => {
    if (document.querySelectorAll('[data-item]').length !== 4) return false;
    Object.defineProperty(window, '__groveSeen', {value: document.body.innerHTML});
    return true;
})()'''):
    raise RuntimeError("Incomplete catalogue")
print("catalogue visible")
"""

_CLICK = """
point = js('''(() => {
    if (window.__groveSeen !== document.body.innerHTML) return null;
    const row = document.querySelectorAll('[data-item]')[__ROW__];
    const radio = row.querySelector('input[name=sku]');
    if (!radio || radio.disabled || radio.value !== radio.defaultValue) return null;
    const r = radio.getBoundingClientRect();
    return [r.x + r.width/2, r.y + r.height/2];
})()''')
if not point:
    raise RuntimeError("Catalogue changed")
click_at_xy(*point)
"""

# All four program strings exist before the selection. No proposed text is executed.
_CHOICES = tuple(_CLICK.replace("__ROW__", n) + FORM.replace("__PICKUP__", "'B'") for n in "0123")


def observe_script(url):
    return open_catalogue(url) + _OBSERVE


def review_script(index):
    if type(index) is not int or not 0 <= index < len(_CHOICES):
        raise ValueError("invalid_row")
    return _CHOICES[index]
