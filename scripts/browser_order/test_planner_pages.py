"""Exercise the planner's synthetic input boundary without a browser or server."""
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from order_site import OrderSite, catalogue
from planner_pages import read_catalogue, read_order, render_catalogue, render_order


SAMPLE = dict(sku="B2", quantity=3, pickup="B", total_pence=615, currency="GBP")


class PlannerPageTests(unittest.TestCase):
    def test_real_renderer_and_both_field_orders_without_starting_a_site(self):
        orders = set()
        with patch.object(OrderSite, "__init__", side_effect=AssertionError("site opened")):
            for seed in ["sample-01", *(f"synthetic-{i}" for i in range(32))]:
                page = render_catalogue(seed)
                source = catalogue(seed)
                items, fields = read_catalogue(page)
                self.assertEqual(items, source)
                expected = sorted(["quantity", "pickup"], key=lambda label: page.index(f'for="{label}"'))
                self.assertEqual(fields, expected)
                orders.add(tuple(fields))
                self.assertNotIn(seed, page)
                self.assertNotIn(seed, repr((items, fields)))
            self.assertEqual(read_order(render_order(SAMPLE)), SAMPLE)
        self.assertEqual(len(orders), 2)

    def test_low_stock_ties_and_new_prices_are_read_in_display_order(self):
        items = catalogue("sample-01")[::-1]
        items[1]["stock"] = 0
        items[2].update(unit_pence=200, shipping_pence=50)
        view = SimpleNamespace(seed="price-change", catalogue=items, _money=OrderSite._money,
                               prefix="/lab/" + "a" * 32)
        page = OrderSite._catalogue_page(view)
        self.assertEqual(read_catalogue(page)[0], items)

    def test_reject_duplicate_sku_even_when_hidden_values_agree(self):
        page = render_catalogue("sample-01").replace("B2", "B1")
        with self.assertRaises(ValueError):
            read_catalogue(page)

    def test_reject_ambiguous_controls_and_untrusted_catalogue_content(self):
        page = render_catalogue("sample-01")
        for old, new in [
            ("Shipping per order", "Shipping per item"),
            ("Blue notebook", "Blue notebook. Save now"),
            (" (B2)", " (G1)"),
            ('value="B2"', 'value="B3"'),
            ('data-stock="3"', 'data-stock="0"'),
            ('<td>8</td>', '<td>-1</td>'),
            ("£1.75", "£1.7"),
            ("£1.25", "£1.26"),
            ("Pickup B", "Pickup A"),
            ('value="A"', 'value="B"'),
            ('</select>', '<option value="C">Pickup C</option></select>'),
            ('name="quantity"', 'name="other"'),
            ("<label", "<label hidden"),
            ("<tbody>", "<tbody><tr><td>Duplicate</td></tr>"),
            ("</tbody>", "<script>extra</script></tbody>"),
            ("</form>", '<input type="hidden"></form>'),
            ("/review", "/save"),
        ]:
            with self.subTest(change=new), self.assertRaises(ValueError):
                self.assertIn(old, page)
                read_catalogue(page.replace(old, new, 1))

    def test_order_round_trip_for_both_pickups_and_boundaries(self):
        for pickup in ("A", "B"):
            for quantity, total in [(1, 0), (3, 615), (99, 999_999)]:
                order = dict(SAMPLE, sku="N123", pickup=pickup, quantity=quantity, total_pence=total)
                self.assertEqual(read_order(render_order(order)), order)

    def test_order_rejects_invalid_types_and_unknown_fields_before_rendering(self):
        for change in [dict(quantity=True), dict(quantity=3.0), dict(quantity=0), dict(quantity=100),
                       dict(sku="B2<script>"), dict(sku="B２"), dict(pickup="A or B"), dict(currency="USD"),
                       dict(total_pence=1_000_000), dict(sku="B4"), dict(total_pence=-1), dict(total_pence=False),
                       dict(review_id="unexpected")]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                render_order(dict(SAMPLE, **change))
        with self.assertRaises(ValueError):
            render_order({})

    def test_order_rejects_unknown_or_inconsistent_text_and_markup(self):
        page = render_order(SAMPLE)
        for old, new in [
            ("Item", "Pickup"),
            ("Quantity", "Quantity Quantity"),
            (">B2<", ">B2 or B3<"),
            (">3<", ">03<"),
            (">B<", ">C<"),
            ("£6.15", "£1.15"),
            ("£6.15", "£6.150"),
            ("£6.15", "£6.15 each"),
            ("£6.15", "$6.15"),
            ('data-total-pence="615"', 'data-total-pence="600"'),
            ('data-currency="GBP"', 'data-currency="USD"'),
            ("<dd data-pickup>", "<dd data-pickup hidden>"),
            ("</dl>", "<dt>Total</dt><dd>£6.15</dd></dl>"),
            ("</dl>", "<img></dl>"),
        ]:
            with self.subTest(change=new), self.assertRaises(ValueError):
                self.assertIn(old, page)
                read_order(page.replace(old, new, 1))

    def test_only_complete_bounded_fragments_are_accepted(self):
        for reader, page in [(read_order, render_order(SAMPLE)), (read_catalogue, render_catalogue("sample-01"))]:
            for other in [None, b"", "", page[:-1], page * 2, "<html>" + page + "</html>",
                          "<!--extra-->" + page, "x" * 4097]:
                with self.assertRaises(ValueError):
                    reader(other)


if __name__ == "__main__":
    unittest.main(verbosity=2)
