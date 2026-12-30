"""One allowlisted browser operation per independently checked lab form observation."""

# The initial catalogue call pinned the markup on this tab. Checked, value and
# selectedIndex are live DOM properties and can change without changing that markup.
_GUARD = """
result = js('''(() => {
    if (window.__groveSeen !== document.body.innerHTML) return null;
    const form = document.querySelector('main > form');
    if (!form || form.method !== 'post' || form.action !== location.href + '/review' ||
        form.elements.length !== 7 || ![...form.elements].every(e =>
            !e.matches(':disabled') && e.checkVisibility({checkOpacity:true, checkVisibilityCSS:true})))
        return null;
    const radios = [...form.querySelectorAll('[data-item] input[name=sku]')];
    const q = form.querySelector('#quantity'), p = form.querySelector('#pickup');
    const button = form.querySelector('button');
    if (radios.length !== 4 || !radios.every((r,i) => r.type === 'radio' && r.required &&
        r.value === r.defaultValue && r.checked === (i === __CHECKED__)) ||
        !q || q.type !== 'number' || !q.required || q.readOnly || q.validity.badInput ||
        q.value !== '__QUANTITY__' || !p || p.type !== 'select-one' || !p.required ||
        p.value !== '__PICKUP__' || p.selectedIndex < 0 || p.options.length !== 3 ||
        ![...p.options].every((o,i) => !o.disabled && o.value === ['', 'A', 'B'][i]) ||
        !button || button.type !== 'submit' || button.innerText !== 'Review order') return null;
    __ACTION__
})()''')
if not result:
    raise RuntimeError("Unexpected form state")
"""

_POINT = """const target = __TARGET__;
    const r = target.getBoundingClientRect();
    const x = r.x + r.width/2, y = r.y + r.height/2;
    if (document.elementFromPoint(x, y) !== target) return null;
    return [x, y];"""

# Templates, replacements and completion labels are fixed before any Android
# request arrives. Only one field is changed in any one browser call.
_ACTIONS = {
    "item": (_POINT.replace("__TARGET__", "radios[__ROW__]"), "click_at_xy(*result)"),
    "quantity": ("return true;", "fill_input('#quantity', '3')"),
    "pickup": ("""p.value = 'B';
    p.dispatchEvent(new Event('change', {bubbles:true}));
    return p.value === 'B';""", ""),
    "review": (_POINT.replace("__TARGET__", "button"), """click_at_xy(*result)
if not wait_for_element("[data-order]", timeout=8):
    raise RuntimeError("Review fields did not load")"""),
}


def _program(step, row):
    action, command = _ACTIONS[step]
    guard = (_GUARD.replace("__CHECKED__", "-1" if step == "item" else row)
             .replace("__QUANTITY__", "3" if step in ("pickup", "review") else "")
             .replace("__PICKUP__", "B" if step == "review" else "")
             .replace("__ACTION__", action.replace("__ROW__", row)))
    return guard + command + '\nprint("' + step + ' visible")\n'


_PROGRAMS = {step: tuple(_program(step, row) for row in "0123") for step in _ACTIONS}


def script(step, index):
    if type(step) is not str or step not in _PROGRAMS:
        raise ValueError("invalid_form_step")
    if type(index) is not int or not 0 <= index < 4:
        raise ValueError("invalid_row")
    return _PROGRAMS[step][index]
