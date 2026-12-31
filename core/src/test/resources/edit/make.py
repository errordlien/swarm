"""Makes the files EditToolsTest changes: python3 make.py FOLDER. Needs python-docx, openpyxl, python-pptx, reportlab and Pillow."""
import sys, tempfile
from docx import Document
from docx.shared import Pt, RGBColor, Inches
from docx.oxml.ns import qn
from docx.oxml import OxmlElement
from PIL import Image
O=sys.argv[1]
LOGO=tempfile.mktemp('.png')
Image.new('RGB',(60,30),(224,165,38)).save(LOGO)
d=Document()
s=d.sections[0]; s.header.paragraphs[0].text='Acme Pty Ltd — Confidential'; s.footer.paragraphs[0].text='Acme footer'
d.add_picture(LOGO)
d.add_heading('Service agreement',0)
d.add_heading('Term',1)
p=d.add_paragraph('This agreement between '); r=p.add_run('Acme Pty Ltd'); r.bold=True; r.font.color.rgb=RGBColor(0xC0,0,0)
p.add_run(' and the '); r=p.add_run('Client');r.italic=True
p.add_run(' starts on 30 June 2026 and it’s renewed yearly.')
# a word split over runs
p=d.add_paragraph(); 
for t in ('The fee is $4,','500',' per mon','th, plus GST.'): p.add_run(t)
d.add_heading('Duties',1)
for t in ('Answer calls','Fix faults','Report monthly'): d.add_paragraph(t,style='List Bullet')
t=d.add_table(rows=1,cols=3,style='Light Grid Accent 1')
for c,x in zip(t.rows[0].cells,('Item','Qty','Price')): c.text=x
for row in (('Router','2','$300'),('Switch','1','$150')):
    for c,x in zip(t.add_row().cells,row): c.text=x
p=d.add_paragraph('Signed for Acme Pty Ltd',style='Intense Quote')
b=OxmlElement('w:bookmarkStart'); b.set(qn('w:id'),'7'); b.set(qn('w:name'),'sig'); p._p.insert(1,b)
e=OxmlElement('w:bookmarkEnd'); e.set(qn('w:id'),'7'); p._p.append(e)
d.add_page_break(); d.add_paragraph('Last page.')
d.save(O+'/contract.docx')

from openpyxl import Workbook
from openpyxl.styles import Font,PatternFill,Border,Side,Alignment
from openpyxl.worksheet.table import Table,TableStyleInfo
from openpyxl.formatting.rule import CellIsRule, ColorScaleRule
from openpyxl.worksheet.datavalidation import DataValidation
from openpyxl.chart import BarChart,Reference
from openpyxl.workbook.defined_name import DefinedName
from openpyxl.comments import Comment
from openpyxl.drawing.image import Image as XI
wb=Workbook(); w=wb.active; w.title='Budget'
w['A1']='Budget 2026'; w['A1'].font=Font(bold=True,size=16,color='1F3A5F'); w.merge_cells('A1:E1')
for i,h in enumerate(('Item','Qty','Price','Cost','Running'),1):
    c=w.cell(3,i,h); c.font=Font(bold=True,color='FFFFFF'); c.fill=PatternFill('solid',fgColor='1F3A5F')
import datetime
for r,(n,q,pz) in enumerate((('Router',2,300),('Switch',1,150),('Cable',10,4.5),('Labour',8,95)),4):
    w.cell(r,1,n); w.cell(r,2,q); w.cell(r,3,pz).number_format='"$"#,##0.00'
    w.cell(r,4,f'=B{r}*C{r}').number_format='"$"#,##0.00'; w.cell(r,5,f'=SUM(D$4:D{r})').number_format='"$"#,##0.00'
w['A8']='Total'; w['A8'].font=Font(bold=True); w['D8']='=SUM(D4:D7)'; w['D8'].font=Font(bold=True); w['D8'].number_format='"$"#,##0.00'; w['D8'].border=Border(top=Side(style='double'))
w['A10']='GST'; w['D10']='=D8*0.1'; w['A11']='Due'; w['D11']=datetime.date(2026,6,30)
w.conditional_formatting.add('D4:D7',CellIsRule(operator='greaterThan',formula=['$D$10'],fill=PatternFill('solid',bgColor='FFC7CE')))
dv=DataValidation(type='whole',operator='greaterThan',formula1='0'); w.add_data_validation(dv); dv.add('B4:B7')
w['C4'].comment=Comment('Check this','Me'); w['A11'].comment=Comment('When?','Me')
w.column_dimensions['A'].width=24; w.freeze_panes='A4'; w.print_area='A1:E11'
ch=BarChart(); ch.add_data(Reference(w,min_col=4,min_row=3,max_row=7),titles_from_data=True); ch.set_categories(Reference(w,min_col=1,min_row=4,max_row=7)); w.add_chart(ch,'G9')
im=XI(LOGO); w.add_image(im,'G2')
s=wb.create_sheet('Summary'); s['A1']='Total cost'; s['B1']='=Budget!D8'; s['A2']='Items'; s['B2']='=COUNTA(Budget!A4:A7)'; s['A3']='Best'; s['B3']="=VLOOKUP(\"Cable\",Budget!$A$4:$D$7,4,FALSE)"; s['A4']='Named'; s['B4']='=SUM(Costs)'; s['A5']='Acme D8 text'; s['B5']='="Budget!D8 is "&Budget!D8'
wb.defined_names['Costs']=DefinedName('Costs',attr_text='Budget!$D$4:$D$7')
t=wb.create_sheet('People list')
for r in (('Name','Team','Pay'),('Ann','Acme',10),('Bob','Acme',20)): t.append(r)
tb=Table(displayName='People',ref='A1:C3'); tb.tableStyleInfo=TableStyleInfo(name='TableStyleMedium9',showRowStripes=True); t.add_table(tb)
t['E1']='=SUM(People[Pay])'
s['B6']="=SUM('People list'!C2:C3)"
wb.save(O+'/budget.xlsx')

from pptx import Presentation
from pptx.util import Inches as I, Pt as P
from pptx.chart.data import CategoryChartData
from pptx.enum.chart import XL_CHART_TYPE
from pptx.dml.color import RGBColor as C
q=Presentation()
a=q.slides.add_slide(q.slide_layouts[0]); a.shapes.title.text='Acme review'; a.placeholders[1].text='June 2026'
b=q.slides.add_slide(q.slide_layouts[1]); b.shapes.title.text='Results'; tf=b.placeholders[1].text_frame; tf.text='Sales up 12%'; 
x=tf.add_paragraph(); x.text='Mostly in Brisbane'; x.level=1; r=x.runs[0]; r.font.bold=True; r.font.color.rgb=C(0xC0,0,0)
x=tf.add_paragraph(); x.text='Costs flat'
b.notes_slide.notes_text_frame.text='Say thanks to Acme'
c=q.slides.add_slide(q.slide_layouts[5]); c.shapes.title.text='Numbers'
g=c.shapes.add_table(3,2,I(1),I(1.8),I(5),I(1.5)).table
for i,row in enumerate((('Region','Sales'),('North','10'),('South','20'))):
    for j,v in enumerate(row): g.cell(i,j).text=v
cd=CategoryChartData(); cd.categories=['Q1','Q2']; cd.add_series('S',(3,5)); c.shapes.add_chart(XL_CHART_TYPE.COLUMN_CLUSTERED,I(6.2),I(1.8),I(3.5),I(3),cd)
c.shapes.add_picture(LOGO,I(1),I(5))
q.save(O+'/deck.pptx')

from reportlab.pdfgen import canvas
k=canvas.Canvas(O+'/form.pdf')
k.drawString(72,760,'Application form'); f=k.acroForm
f.textfield(name='full_name',tooltip='Full name',x=72,y=700,width=200,height=20)
f.checkbox(name='agree',tooltip='I agree',x=72,y=660,size=16)
f.choice(name='state',tooltip='State',value='QLD',options=['QLD','NSW','VIC'],x=72,y=620,width=80,height=20)
f.radio(name='plan',value='A',x=72,y=580,selected=True); f.radio(name='plan',value='B',x=110,y=580)
k.showPage()
for i in (2,3): k.drawString(72,760,f'This is page {i}'); k.showPage()
k.save()
