package dev.evilkt.kdart

import com.google.gson.JsonParser
import kotlin.test.*

class DartCallTest {
    private fun binding(signature: String) = DartCall("ui", JsonParser.parseString(signature).asJsonObject)

    @Test fun namedArgumentsStayInEvaluationOrderAndDefaultsAreOmitted() {
        val call = binding("""{
            "kind":"constructor", "target":"Text", "parameters":[
              {"name":"data"}, {"name":"style","named":true},
              {"name":"textAlign","named":true}, {"name":"maxLines","named":true}
            ]}""")
        val args = listOf(null to "label()", "maxLines" to "limit()", "style" to "paint()")
        assertEquals("ui.Text(label(), maxLines: limit(), style: paint())", call.emit(args))
        assertEquals("ui.Text(label(), style: null)", call.emit(listOf(null to "label()", "style" to "null")))
    }

    @Test fun dartLabelsAreAlsoEmittedForPositionalKotlinArguments() {
        val call = binding("""{"name":"Center","parameters":[{"name":"child","named":true}]}""")
        assertEquals("ui.Center(child: item)", call.emit(listOf(null to "item")))
    }

    @Test fun constantsAndListsHaveNoSyntheticDartWrappers() {
        val icon = binding("""{"kind":"constant","target":"Icons.add","parameters":[]}""")
        assertEquals("ui.Icons.add", icon.emit(emptyList()))
        val list = binding("""{"kind":"list","target":"Widget","parameters":[]}""")
        assertEquals("<ui.Widget>[a, b]", list.emit(listOf(null to "a", null to "b")))
    }

    @Test fun targetMustBeANameNotAnExpression() {
        assertFailsWith<IllegalArgumentException> {
            binding("""{"target":"make()","parameters":[]}""")
        }
    }
}
